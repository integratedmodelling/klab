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
import org.geotools.api.filter.Filter;
import org.geotools.data.simple.SimpleFeatureIterator;
import org.geotools.geometry.jts.ReferencedEnvelope;
import org.hortonmachine.gears.io.geoparquet.HMGeoParquet;
import org.hortonmachine.gears.io.stac.assets.handlers.GeoParquetHandler;
import org.hortonmachine.gears.libs.monitor.DummyProgressMonitor;
import org.hortonmachine.gears.libs.monitor.LogProgressMonitor;
import org.integratedmodelling.klab.Logging;
import org.integratedmodelling.klab.stac.STACAssetParser;

public class STACFeatureExtension {
	
	
	public static FeatureSource<SimpleFeatureType, SimpleFeature> getFeatures(JSONObject assetNode) throws Exception {
		List<SimpleFeature> featureList = new ArrayList<>();
		
		String href =assetNode.get("href").toString();
		// with the authentication of the user if needed
	    JSONObject body = STACAccess.getJson(href);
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
		return getFeatures(assets, null);
	}

	/**
	 * Read the features of vector assets, GeoJSON or GeoParquet, all with a common type in EPSG:4326.
	 *
	 * <p>The GeoJSON assets are read whole. The GeoParquet assets are read in place where possible (http(s),
	 * public and credentialed s3, local files) and, if a bbox is passed, only the features whose bbox
	 * intersects it are read: DuckDB then fetches only the row groups it needs.</p>
	 *
	 * @param assets the vector assets.
	 * @param extent the extent to read the GeoParquet assets on, in its own CRS (as the one of the context),
	 *          transformed once to the CRS of each asset. <code>null</code> for all the features.
	 * @return the features of all the assets.
	 * @throws Exception if no features are found or an asset can't be read.
	 */
	public static FeatureSource<SimpleFeatureType, SimpleFeature> getFeatures(List<HMStacAsset> assets,
			ReferencedEnvelope extent) throws Exception {
		CoordinateReferenceSystem targetCRS = HMCrsRegistry.INSTANCE.getCrs("4326");
		FeatureCollector collector = new FeatureCollector(targetCRS);

		for (HMStacAsset asset : assets) {
			if (asset.getHandler() instanceof GeoParquetHandler) {
				readGeoParquet(asset, (GeoParquetHandler) asset.getHandler(), extent, collector);
				continue;
			}
			String href = asset.getAssetNode().get("href").asString();
			// through the access of the asset (authentication, s3), else the one of the user
			HMStacAccess access = asset.getAccess() != null ? asset.getAccess() : STACAccess.get();
			JSONObject body = new JSONObject(STACAccess.readString(access, href));
			// GeoJSON is in WGS84 if the asset doesn't declare otherwise
			Integer assetEpsg = asset.getEpsg() != null ? asset.getEpsg() : 4326;
			HMCrsTransformer transformer = assetEpsg.equals(4326) ? null
					: new HMCrsTransformer(HMCrsRegistry.INSTANCE.getCrs(String.valueOf(assetEpsg), true), targetCRS);
			if (transformer != null) {
				transformer.setAcceptLenientDatumShift(true);
			}
			JSONArray features = body.getJSONArray("features");
			Iterator<Object> featureIterator = features.iterator();
			while (featureIterator.hasNext()) {
				JSONObject feature = (JSONObject) featureIterator.next();
				collector.add(GeoJSONReader.parseFeature(feature.toString()), transformer);
			}
		}

		if (collector.features.isEmpty()) {
			throw new Exception("No features found");
		}

		MemoryDataStore dataStore = new MemoryDataStore(collector.type4326);
		dataStore.addFeatures(collector.features);
		return dataStore.getFeatureSource(collector.type4326.getTypeName());
	}

	/**
	 * Read the features of a GeoParquet asset, limited to an extent if passed.
	 *
	 * @param extent the extent in its own CRS, transformed to the CRS of the data for the filter, which
	 *          DuckDB applies on the stored coordinates.
	 */
	private static void readGeoParquet(HMStacAsset asset, GeoParquetHandler handler, ReferencedEnvelope extent,
			FeatureCollector collector) throws Exception {
		String streamingUrl = handler.getStreamingUrl();
		if (streamingUrl == null) {
			Logging.INSTANCE.warn("GeoParquet asset " + asset.getId() + " needs an authentication other than S3:"
					+ " downloaded whole, the bbox filter only applies after the download");
		} else {
			Logging.INSTANCE.debug("GeoParquet asset " + asset.getId() + " read in place from " + streamingUrl);
		}
		// a logging monitor: the fallback to the download, if reading in place fails, is reported
		try (HMGeoParquet parquet = handler.open(new LogProgressMonitor())) {
			// the CRS of the data, else the one declared by the asset, else lon/lat
			CoordinateReferenceSystem dataCrs = parquet.getSchema().getCoordinateReferenceSystem();
			if (dataCrs == null) {
				dataCrs = asset.getEpsg() != null && asset.getEpsg() != 4326
						? HMCrsRegistry.INSTANCE.getCrs(String.valueOf(asset.getEpsg()), true)
						: collector.targetCRS;
			}
			HMCrsTransformer transformer = null;
			if (!HMCrsRegistry.crsEquals(dataCrs, collector.targetCRS)) {
				transformer = new HMCrsTransformer(dataCrs, collector.targetCRS);
				transformer.setAcceptLenientDatumShift(true);
			}
			Filter filter = null;
			if (extent != null) {
				// bboxFilter takes the extent in the CRS of the data: transformed once, if in another CRS
				CoordinateReferenceSystem extentCrs = extent.getCoordinateReferenceSystem();
				ReferencedEnvelope dataExtent = extentCrs == null || HMCrsRegistry.crsEquals(extentCrs, dataCrs)
						? extent
						: extent.transform(dataCrs, true);
				filter = parquet.bboxFilter(dataExtent);
				Logging.INSTANCE.debug("GeoParquet asset " + asset.getId() + " filtered on " + dataExtent
						+ ", data bounds " + parquet.getBounds());
			}
			// the features are read lazily while the data is open: copied here
			int before = collector.features.size();
			long start = System.currentTimeMillis();
			try (SimpleFeatureIterator it = parquet.read(filter).features()) {
				while (it.hasNext()) {
					collector.add(it.next(), transformer);
				}
			}
			Logging.INSTANCE.debug("GeoParquet asset " + asset.getId() + ": " + (collector.features.size() - before)
					+ " features read in " + (System.currentTimeMillis() - start) + " ms");
		}
	}

	/**
	 * @param assetNode the asset as JSON.
	 * @return true if the asset is read as GeoParquet.
	 */
	public static boolean isGeoParquet(JSONObject assetNode) {
		HMStacAsset asset = STACAssetParser.toHMStacAsset("asset", assetNode);
		return asset != null && asset.getHandler() instanceof GeoParquetHandler;
	}

	/**
	 * Read the type of the features of a vector asset: for GeoParquet from the metadata of the file, without
	 * reading the features, else from the features.
	 *
	 * @param assetNode the asset as JSON.
	 * @return the feature type.
	 * @throws Exception if the asset can't be read.
	 */
	public static SimpleFeatureType getSchema(JSONObject assetNode) throws Exception {
		HMStacAsset asset = STACAssetParser.toHMStacAsset("asset", assetNode);
		if (asset != null && asset.getHandler() instanceof GeoParquetHandler) {
			// with the authentication of the user if needed
			asset = new HMStacAsset(asset.getId(), asset.getAssetNode(), STACAccess.get());
			try (HMGeoParquet parquet = ((GeoParquetHandler) asset.getHandler()).open(new DummyProgressMonitor())) {
				return parquet.getSchema();
			}
		}
		return getFeatures(assetNode).getSchema();
	}

	/**
	 * Collect features of different sources with the common type of the first one, in EPSG:4326, so that the
	 * store returns them all.
	 */
	private static class FeatureCollector {
		final CoordinateReferenceSystem targetCRS;
		final List<SimpleFeature> features = new ArrayList<>();
		SimpleFeatureType type4326;

		FeatureCollector(CoordinateReferenceSystem targetCRS) {
			this.targetCRS = targetCRS;
		}

		/**
		 * @param feat the feature.
		 * @param transformer to 4326, <code>null</code> if already in 4326.
		 */
		void add(SimpleFeature feat, HMCrsTransformer transformer) throws Exception {
			SimpleFeatureType type = feat.getFeatureType();
			if (type4326 == null) {
				SimpleFeatureTypeBuilder builder = new SimpleFeatureTypeBuilder();
				builder.setName(type.getTypeName());
				builder.setCRS(targetCRS);
				for (var ad : type.getAttributeDescriptors()) {
					if (ad instanceof GeometryDescriptor) {
						builder.add(ad.getLocalName(), Geometry.class, targetCRS);
					} else {
						builder.add(ad.getLocalName(), ad.getType().getBinding());
					}
				}
				type4326 = builder.buildFeatureType();
			}

			Geometry vectorGeom = (Geometry) feat.getDefaultGeometry();
			Geometry geom4326 = transformer == null || vectorGeom == null ? vectorGeom : transformer.transform(vectorGeom);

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
			features.add(updatedFeature);
		}
	}

	public static FeatureSource<SimpleFeatureType, SimpleFeature> getFeatures(JSONObject catalogData, String collectionId, List<Double> bbox, ITimeInstant start, ITimeInstant end) throws Exception {
		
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

		    HttpResponse<JsonNode> response = STACAccess.postJson(searchEndpoint, searchPayload);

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