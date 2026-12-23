package org.integratedmodelling.klab.stac;

import java.io.File;
import java.net.URL;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.geotools.api.feature.type.AttributeDescriptor;
import org.integratedmodelling.kim.api.IParameters;
import org.integratedmodelling.klab.api.data.IGeometry;
import org.integratedmodelling.klab.api.data.IResource;
import org.integratedmodelling.klab.api.data.IResource.Builder;
import org.integratedmodelling.klab.api.data.IResourceCatalog;
import org.integratedmodelling.klab.api.data.adapters.IResourceValidator;
import org.integratedmodelling.klab.api.knowledge.IMetadata;
import org.integratedmodelling.klab.api.provenance.IActivity.Description;
import org.integratedmodelling.klab.api.provenance.IArtifact.Type;
import org.integratedmodelling.klab.api.runtime.monitoring.IMonitor;
import org.integratedmodelling.klab.common.Geometry;
import org.integratedmodelling.klab.data.resources.Resource;
import org.integratedmodelling.klab.data.resources.ResourceBuilder;
import org.integratedmodelling.klab.exceptions.KlabIllegalArgumentException;
import org.integratedmodelling.klab.exceptions.KlabUnimplementedException;
import org.integratedmodelling.klab.exceptions.KlabInternalErrorException;
import org.integratedmodelling.klab.rest.CodelistReference;
import org.integratedmodelling.klab.rest.MappingReference;
import org.integratedmodelling.klab.rest.ResourceCRUDRequest;
import org.integratedmodelling.klab.stac.extensions.STACFeatureExtension;
import org.integratedmodelling.klab.utils.Pair;
import org.integratedmodelling.klab.utils.Utils;
import org.integratedmodelling.klab.utils.s3.S3URLUtils;

import kong.unirest.json.JSONObject;

/**
 * A field to validate if the GeoJSON is compliant with the STAC specification
 * @author igc
 *
 */
public class STACValidator implements IResourceValidator {

    @Override
    public Builder validate(String urn, URL url, IParameters<String> userData, IMonitor monitor) {
        if (!canHandle(null, userData)) {
            throw new IllegalArgumentException("STAC specifications are invalid or incomplete");
        }
        String collectionUrl = userData.get("collection", String.class);
        if (S3URLUtils.isS3Endpoint(collectionUrl)) {
            // s3:// collections (static catalogs on buckets) are used through their https url
            collectionUrl = STACAccess.toHttpUrl(collectionUrl);
            userData.put("collection", collectionUrl);
        }
        String collectionId = userData.get("collectionId", String.class);
        JSONObject collectionData = STACUtils.requestMetadata(collectionUrl, "collection");
        if (collectionId == null) {
            collectionId = collectionData.getString("id");
            userData.put("collectionId", collectionId);
        }

        IGeometry geometry = null;
        if (!userData.contains("asset") && !userData.contains("jsonSelector")) {
            geometry = STACCollectionParser.readGeometry(collectionData, true);
        } else {
            geometry = STACCollectionParser.readGeometry(collectionData, false);
        }
        Builder builder = new ResourceBuilder(urn).withParameters(userData).withGeometry(geometry).withType(Type.OBJECT);

        // The default URL of the resource is the collection endpoint. May be overwritten.
        builder.withMetadata(IMetadata.DC_URL, collectionUrl);

        JSONObject assetNode = null;

	        if (userData.contains("asset")) {
	        	if(userData.contains("cog")) {
	        		throw new KlabIllegalArgumentException("STAC asset and cog URL both shouldn't be provided while importing");
	        	}
	            String requestedAssetId = userData.get("asset", String.class);
	            assetNode = STACCollectionParser.readAssetInformationFromCollection(collectionUrl, collectionData, requestedAssetId);
	        }
	        
	        if (userData.contains("jsonSelector")) {
	            if (!userData.contains("jsonValue")) {
	                throw new KlabIllegalArgumentException("Both jsonSelector and jsonValue must be provided");
	            }
	            
	            if(userData.contains("cog")) {
	            	throw new KlabIllegalArgumentException("jsonSelector and jsonValue shouldn't be provided along with cog URL while importing");
	            }
	
	            Predicate<JSONObject> predicate = STACPathExpression.STACAssetPredicate
	                    .fromKongJsonObject(userData.get("jsonSelector", String.class), userData.get("jsonValue", String.class));
	
	            assetNode = STACCollectionParser.readAssetInformationFromCollection(collectionUrl, collectionData, predicate);
	
	        }
	        
	        JSONObject vectorAsset = assetNode == null ? null : assetNode.getJSONObject(assetNode.keys().next());
	        if (vectorAsset == null || vectorAsset.get("href").toString().endsWith("json")
	                || STACFeatureExtension.isGeoParquet(vectorAsset)) {
	        	// Importing Vector from STAC
	        	if (assetNode == null) { // Import all the features from STAC 
	        		monitor.info("Importing Vectors from STAC Item Geometries from Item Metadata");
	        		readMetadata(collectionData, builder);
	        	} else {
	        		// The Asset is a Vector in itself, targeting the Asset like WFS
	        		monitor.info("Targetting Vector Assets from STAC Items");
	        		Map<String, Class<?>> attributeTypes = new HashMap<>();
	        		try {
	        			// GeoParquet from the metadata of the file, GeoJSON from its features
	        			var schema = STACFeatureExtension.getSchema(vectorAsset);
		        		
		        		String geomName = schema.getGeometryDescriptor().getName().toString();
		        		for (AttributeDescriptor ad : schema.getAttributeDescriptors()) {

		        			if (ad.getLocalName().equals(geomName)) {
		        				// set shape dimensionality from geometry type: 0 = point, 1 = line, 2 = polygon
		        				continue;
		        			} else {
		        				// store attribute ID and type
		        				attributeTypes.put(ad.getName().toString(), ad.getType().getBinding());
		        				builder.withAttribute(ad.getName().toString(), Utils.getArtifactType(ad.getType().getBinding()), false,
		        						true);
		        			}
		        		}
	        		} catch (Exception e) {
	        			throw new KlabInternalErrorException("Unable to import Vector Resource from STAC: " + e.getMessage());
	        		}
	        	}
	        	return builder;
	        }

        // Rasters from a time series (e.g. monthly items): a grid time dimension makes the engine read the
        // resource again at each time step, and the encoder picks the item of the step. No start/end: the
        // temporal coverage stays open, so a context outside the items' period still resolves (the encoder
        // falls back to the closest item).
        if (STACCollectionParser.isTimeSeries(collectionUrl, collectionData)) {
            monitor.info("STAC collection " + collectionId + " is a time series: the resource will be read at each time step");
            builder.withGeometry(((Geometry) geometry).withTimeType("grid"));
        }


        String assetId = assetNode.keys().next();
        JSONObject asset = assetNode.getJSONObject(assetId);
        String href = asset.getString("href");
        // legacy credentials of known S3 compatible services, only if no authentication of the user
        // (URL_AUTH_KEYS) applies to the asset
        if (S3URLUtils.isS3Endpoint(href) && !STACAccess.get().isAuthenticated(href)) {
        	if (href.contains("waw3")) {
        		userData.put("s3EndpointUrl", "https://s3.waw3-1.cloudferro.com");
        	} else if (href.contains("waw4")) {
        		userData.put("s3EndpointUrl", "https://s3.waw4-1.cloudferro.com");
        	} else if (collectionUrl.contains("https://stac.dataspace.copernicus.eu/")){
        		userData.put("s3EndpointUrl", "https://eodata.dataspace.copernicus.eu/");
        	} else {
        		userData.put("s3EndpointUrl", "unknown");
        	}
        	
        }

        Type type = readRasterDataType(asset);
        // Currently, only files:values is supported. If needed, the classification extension could
        // be used too.
        Map<String, Object> vals = STACAssetParser.getFileValues(asset);
        if (!vals.isEmpty()) {
            CodelistReference codelist = populateCodelist(assetId, vals);
            if (type == null) {
                type = codelist.getType();
            }
            builder.addCodeList(codelist);
        }
        if (type != null) {
            builder.withType(type);
        }
        generateCodeList(builder, assetId, asset);

        if (userData.contains("cog")) {
            if (userData.get("cog") != null) {
                builder.withType(Type.NUMBER);
            }
        }

        readMetadata(collectionData, builder);
        return builder;
    }

    private void generateCodeList(Builder builder, String assetId, JSONObject asset) {
        Type type = readRasterDataType(asset);
        // Currently, only files:values is supported. If needed, the classification extension could
        // be used too.
        Map<String, Object> vals = STACAssetParser.getFileValues(asset);
        if (!vals.isEmpty()) {
            CodelistReference codelist = populateCodelist(assetId, vals);
            if (type == null) {
                type = codelist.getType();
            }
            builder.addCodeList(codelist);
        }
        if (type != null) {
            builder.withType(type);
        }
    }
    
    
    private Type readRasterDataType(JSONObject asset) {
    	
    	if (asset.has("type")) {
    		if(asset.get("type").toString().contains("image/tiff")) { // Numbers
    			return Type.NUMBER;
    		}
    	}
        if (!asset.has("raster:bands")) {
            return null;
        }

        if (asset.getJSONArray("raster:bands").isEmpty()
                || !asset.getJSONArray("raster:bands").getJSONObject(0).has("data_type")) {
            // We assume that most rasters are numeric. When in doubt, we set the default to Number
            return Type.NUMBER;
        }
        String type = asset.getJSONArray("raster:bands").getJSONObject(0).getString("data_type");
        // https://github.com/stac-extensions/raster?tab=readme-ov-file#data-types
        final Set<String> NUMERIC_DATA_TYPES = Set.of("int8", "int16", "int32", "int64", "uint8", "unit16", "uint32", "uint64",
                "float16", "float32", "float64");
        if (NUMERIC_DATA_TYPES.contains(type)) {
            return Type.NUMBER;
        }
        final Set<String> COMPLEX_DATA_TYPES = Set.of("cint16", "cint32", "cfloat32", "cfloat64");
        if (COMPLEX_DATA_TYPES.contains(type)) {
            throw new KlabUnimplementedException("STAC resource contains raster of complex numbers.");
        }
        // The only possible value left is a generic "other".
        // It could be boolean, string, higher precision numbers, or any other type.
        return null;
    }

    private CodelistReference populateCodelist(String assetId, Map<String, Object> vals) {
        CodelistReference codelist = new CodelistReference();
        codelist.setId(assetId.toUpperCase());
        codelist.setName(assetId);
        codelist.setAuthority(false);
        codelist.setVersion("0.0.1");
        MappingReference direct = new MappingReference();
        MappingReference inverse = new MappingReference();
        vals.entrySet().forEach(code -> {
            direct.getMappings().add(new Pair<>(code.getKey(), (String) code.getValue()));
            codelist.getCodeDescriptions().put(code.getKey(), (String) code.getValue());
        });
        Type type = STACUtils.inferValueType(vals.entrySet().stream().findFirst().get().getKey());
        codelist.setType(type);
        codelist.setDirectMapping(direct);
        codelist.setInverseMapping(inverse);
        return codelist;
    }

    private void readMetadata(final JSONObject json, Builder builder) {
        // We could check the doi only if the Scientific Notation extension is provided, but we can
        // try anyway
        String doi = STACUtils.readDOI(json);
        if (doi != null && !doi.isBlank()) {
            builder.withMetadata(IMetadata.DC_URL, doi);
            String authors = STACUtils.readDOIAuthors(doi);
            if (authors != null) {
                builder.withMetadata(IMetadata.DC_CREATOR, authors);
            }
        }

        String description = STACUtils.readDescription(json);
        if (description != null && !description.isBlank()) {
            builder.withMetadata(IMetadata.DC_COMMENT, description);
        }

        String keywords = STACUtils.readKeywords(json);
        if (keywords != null && !keywords.isBlank()) {
            builder.withMetadata(IMetadata.IM_KEYWORDS, keywords);
        }

        String title = STACUtils.readTitle(json);
        if (title != null && !title.isBlank()) {
            builder.withMetadata(IMetadata.DC_TITLE, title);
        }

        String license = STACUtils.readLicense(json);
        if (license != null && !license.isBlank()) {
            builder.withMetadata(IMetadata.DC_RIGHTS, license);
        }
    }

    @Override
    public IResource update(IResource resource, ResourceCRUDRequest updateData) {
        ((Resource) resource).update(updateData);
        return resource;
    }

    @Override
    public List<Operation> getAllowedOperations(IResource resource) {
        return Collections.emptyList();
    }

    @Override
    public boolean isObservationAllowed(IResource resource, Map<String, String> urnParameters, Description description) {
        // TODO Auto-generated method stub
        return false;
    }

    @Override
    public IResource performOperation(IResource resource, String operationName, IParameters<String> parameters,
            IResourceCatalog catalog, IMonitor monitor) {
        // TODO Auto-generated method stub
        return null;
    }

    @Override
    public boolean canHandle(File resource, IParameters<String> parameters) {
        return resource == null && parameters.contains("collection");
    }

    @Override
    public Collection<File> getAllFilesForResource(File file) {
        // TODO Auto-generated method stub
        return null;
    }

    @Override
    public Map< ? extends String, ? extends Object> describeResource(IResource resource) {
        // TODO Auto-generated method stub
        return null;
    }

}
