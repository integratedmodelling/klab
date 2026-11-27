package org.integratedmodelling.klab.stac.extensions;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import org.geotools.api.data.FeatureSource;
import org.geotools.data.geojson.GeoJSONReader;
import org.geotools.data.memory.MemoryDataStore;
import org.geotools.geojson.feature.FeatureJSON;
import org.geotools.geometry.jts.JTS;
import org.geotools.referencing.CRS;
import org.integratedmodelling.klab.stac.STACAccess;
import org.integratedmodelling.klab.stac.STACUtils;
import org.hortonmachine.gears.io.stac.auth.HMStacAccess;
import org.locationtech.jts.geom.Geometry;
import org.geotools.api.feature.simple.SimpleFeature;
import org.geotools.api.feature.simple.SimpleFeatureType;
import org.geotools.api.referencing.crs.CoordinateReferenceSystem;
import org.geotools.api.referencing.operation.MathTransform;
import org.hortonmachine.gears.io.stac.HMStacItem;
import org.hortonmachine.gears.utils.crs.HMCrsRegistry;
import org.hortonmachine.gears.utils.crs.HMCrsTransformer;

import kong.unirest.HttpResponse;
import kong.unirest.JsonNode;
import kong.unirest.json.JSONArray;
import kong.unirest.json.JSONObject;
import org.integratedmodelling.klab.api.observations.scale.time.ITimeInstant;
import java.time.*;
import org.hortonmachine.gears.io.stac.HMStacAsset;
import org.geotools.feature.simple.SimpleFeatureTypeBuilder;
import org.geotools.feature.simple.SimpleFeatureBuilder;
import org.geotools.api.feature.type.GeometryDescriptor;

public class STACFeatureExtension {
	
	
	public static FeatureSource<SimpleFeatureType, SimpleFeature> getFeatures(JSONObject assetNode) throws Exception {
        return getFeatures(assetNode, STACAccess.get());
    }

    public static FeatureSource<SimpleFeatureType, SimpleFeature> getFeatures(JSONObject assetNode, HMStacAccess access)
            throws Exception {
		List<SimpleFeature> featureList = new ArrayList<>();
		
		String href =assetNode.get("href").toString();
		// with the authentication of the user if needed
	    JSONObject body = STACAccess.getJson(access, href);
	    JSONArray features = body.getJSONArray("features");
	    Iterator<Object> featureIterator = features.iterator();

	    while (featureIterator.hasNext()) {
	        JSONObject feature = (JSONObject) featureIterator.next();
	        SimpleFeature feat = GeoJSONReader.parseFeature(feature.toString());
	        featureList.add(feat);
	    }
		

		if (featureList.isEmpty()) {
		    throw new Exception("No features found");
		}

		SimpleFeatureType type = featureList.get(0).getFeatureType();
		MemoryDataStore dataStore = new MemoryDataStore(type);
		dataStore.addFeatures(featureList);
		return dataStore.getFeatureSource(type.getTypeName());
	}
	
	public static FeatureSource<SimpleFeatureType, SimpleFeature> getFeatures(List<HMStacAsset> assets) throws Exception {
        return getFeatures(assets, STACAccess.get());
    }

    public static FeatureSource<SimpleFeatureType, SimpleFeature> getFeatures(List<HMStacAsset> assets,
            HMStacAccess fallbackAccess) throws Exception {
		List<SimpleFeature> featureList = new ArrayList<>();
		CoordinateReferenceSystem targetCRS = HMCrsRegistry.INSTANCE.getCrs("4326");
		SimpleFeatureType type4326 = null;
    	
		for (HMStacAsset asset : assets) {
			String href = asset.getAssetNode().get("href").asString();
			// through the access of the asset (authentication, s3), else the one of the user
			HMStacAccess access = asset.getAccess() != null ? asset.getAccess() : fallbackAccess;
		    JSONObject body = new JSONObject(STACAccess.readString(access, href));
		    // GeoJSON is in WGS84 if the asset doesn't declare otherwise
		    Integer assetEpsg = asset.getEpsg() != null ? asset.getEpsg() : 4326;
		    JSONArray features = body.getJSONArray("features");
		    Iterator<Object> featureIterator = features.iterator();
		    

		    while (featureIterator.hasNext()) {
		        JSONObject feature = (JSONObject) featureIterator.next();
		        SimpleFeature feat = GeoJSONReader.parseFeature(feature.toString());
		        var transformer = new HMCrsTransformer(HMCrsRegistry.INSTANCE.getCrs(
	        			String.valueOf(assetEpsg), true), targetCRS);
	        	transformer.setAcceptLenientDatumShift(true);
	        	
	        	if (type4326 == null) {
	        		SimpleFeatureType type = feat.getFeatureType();
	        	
	        		SimpleFeatureTypeBuilder builder = new SimpleFeatureTypeBuilder();
	        		builder.setName(type.getTypeName());
	        		builder.setCRS(targetCRS);

	        		for (var ad : type.getAttributeDescriptors()) {
	        		    if (ad instanceof GeometryDescriptor) {
	        		    	builder.add(
	        		                ad.getLocalName(),
	        		                Geometry.class,
	        		                targetCRS
	        		            );
	        		    } else {
	        		    	 builder.add(
	        		    	            ad.getLocalName(),
	        		    	            ad.getType().getBinding()
	        		    	        );
	        		    }
	        		}
	        		type4326 = builder.buildFeatureType();
	        	}
	        	
		        // all the features with the common type, so that the store returns them all, the geometries
		        // transformed to 4326 if needed
		        SimpleFeatureType type = feat.getFeatureType();
		        Geometry vectorGeom = (Geometry) feat.getDefaultGeometry();
		        Geometry geom4326 = assetEpsg.equals(4326) || vectorGeom == null ? vectorGeom : transformer.transform(vectorGeom);

		        SimpleFeatureBuilder fb = new SimpleFeatureBuilder(type4326);
		        for (var ad : type.getAttributeDescriptors()) {
		            String name = ad.getLocalName();
		            if (type4326.getDescriptor(name) == null) {
		                // attributes missing in the first feature of the type are not kept
		                continue;
		            }
		            if (ad instanceof GeometryDescriptor) {
		                fb.set(name, geom4326);
		            } else {
		                fb.set(name, feat.getAttribute(name));
		            }
		        }
		        SimpleFeature updatedFeature = fb.buildFeature(feat.getID());
		        updatedFeature.setDefaultGeometry(geom4326);
		        featureList.add(updatedFeature);
		    }
		}
		
		if (featureList.isEmpty()) {
		    throw new Exception("No features found");
		}

		MemoryDataStore dataStore = new MemoryDataStore(type4326);
		dataStore.addFeatures(featureList);
		return  dataStore.getFeatureSource(type4326.getTypeName());
	}
	
	
	public static FeatureSource<SimpleFeatureType, SimpleFeature> getFeatures(JSONObject catalogData, String collectionId, List<Double> bbox, ITimeInstant start, ITimeInstant end) throws Exception {
        return getFeatures(catalogData, collectionId, bbox, start, end, STACAccess.get());
    }

    public static FeatureSource<SimpleFeatureType, SimpleFeature> getFeatures(JSONObject catalogData, String collectionId,
            List<Double> bbox, ITimeInstant start, ITimeInstant end, HMStacAccess access) throws Exception {
		
		String searchEndpoint = STACUtils.getLinkTo(catalogData, "search")
		        .orElseThrow(() -> new Exception("Search Link not found for the Catalog"));
		
		List<SimpleFeature> featureList = new ArrayList<>();
		JSONArray bboxArray = new JSONArray();
		for (Double v : bbox) {
		    bboxArray.put(v);
		}
		

		JSONObject searchPayload = new JSONObject()
				.put("limit", 1000)
				.put("bbox", bboxArray)
				.put("collections", new JSONArray().put(collectionId));

		while (searchEndpoint != null) {

		    HttpResponse<JsonNode> response = STACAccess.postJson(access, searchEndpoint, searchPayload);

		    JSONObject body = response.getBody().getObject();
		    JSONArray features = body.getJSONArray("features");
		    
		    Iterator<Object> featureIterator = features.iterator();

		    while (featureIterator.hasNext()) {
		        try {
		            JSONObject feature = (JSONObject) featureIterator.next();
		            SimpleFeature feat = GeoJSONReader.parseFeature(feature.toString());
		            HMStacItem item = HMStacItem.fromSimpleFeature(feat);
		            DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
		            
		            if (item.getStartTimestamp() == null || item.getEndTimestamp() == null) { // Assume best case scenario
		            	featureList.add(feat);
		            	continue;
		            } 
		            
	            	long itemStart = LocalDateTime
                            .parse(item.getStartTimestamp(), formatter)
                            .atZone(ZoneOffset.UTC)
                            .toInstant()
                            .toEpochMilli();

                    long itemEnd = LocalDateTime
                            .parse(item.getEndTimestamp(), formatter)
                            .atZone(ZoneOffset.UTC)
                            .toInstant()
                            .toEpochMilli();
                    if (start.getMilliseconds() >= itemStart && end.getMilliseconds() <= itemEnd) {
                    	featureList.add(feat);
                    }
		        } catch (Exception e) {
		            e.printStackTrace();
		        }
		    }
		    searchEndpoint = null;
		    if (body.has("links")) {
		        JSONArray links = body.getJSONArray("links");

		        for (Object obj : links) {
		            JSONObject link = (JSONObject) obj;

		            if ("next".equalsIgnoreCase(link.optString("rel"))) {
		            	String searchEndpointNew = link.getString("href");
		            	if (searchEndpointNew.equals(searchEndpoint)) {
		            		searchEndpoint = null;
		            	}
		                break;
		            }
		        }
		    }
		}
		if (featureList.isEmpty()) {
			throw new Exception("No features found for the given parameters");
		}
		
        SimpleFeatureType type = featureList.get(0).getType();
        MemoryDataStore dataStore = new MemoryDataStore(type);
        dataStore.addFeatures(featureList);
        return dataStore.getFeatureSource(type.getTypeName());
    }
}