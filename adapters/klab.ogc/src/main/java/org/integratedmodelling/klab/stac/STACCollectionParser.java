package org.integratedmodelling.klab.stac;

import java.time.Instant;
import java.util.*;
import java.util.function.Predicate;

import org.integratedmodelling.klab.api.data.IGeometry;
import org.integratedmodelling.klab.common.Geometry;
import org.integratedmodelling.klab.common.GeometryBuilder;
import org.integratedmodelling.klab.components.geospace.extents.Projection;
import org.integratedmodelling.klab.exceptions.KlabResourceAccessException;
import org.integratedmodelling.klab.exceptions.KlabResourceNotFoundException;

import kong.unirest.HttpResponse;
import kong.unirest.JsonNode;
import kong.unirest.json.JSONArray;
import kong.unirest.json.JSONObject;

public class STACCollectionParser {
    public static String readTitle(JSONObject collection) {
        return collection.has("title") ? collection.getString("title") : collection.getString("id");
    }

    public static String readCollectionId(JSONObject collection) {
        return collection.getString("id");
    }

    /**
     * Obtains the geometry from the collection data.
     * Currently, only available for dynamic collections.
     * @param parameters
     * @return geometry
     */
    public static IGeometry readGeometry(JSONObject collection, boolean featureOnly) {
    	
    	GeometryBuilder gBuilder = Geometry.builder();

        JSONObject extent = collection.getJSONObject("extent");
        List bbox = extent.getJSONObject("spatial").getJSONArray("bbox").getJSONArray(0).toList();
        gBuilder.space().boundingBox(Double.valueOf(bbox.get(0).toString()), Double.valueOf(bbox.get(2).toString()),
                Double.valueOf(bbox.get(1).toString()), Double.valueOf(bbox.get(3).toString())); // In STAC, the geometry obj should necessarily be in WGS84 so it's good
        
        // IMPORTANT: In k.LAB it's minX, maxX, minY, maxY; but in STAC or geoserver the bbox is
        // minX, minY, maxX, maxY

        // Avoid setting the time since, they get filtered later on
        
//        List interval = extent.getJSONObject("temporal").getJSONArray("interval").getJSONArray(0).toList();
//        if (interval.get(0) != null) {
//            gBuilder.time().start(Instant.parse(interval.get(0).toString()).toEpochMilli());
//        }
//        if (interval.size() > 1 && interval.get(1) != null) {
//            gBuilder.time().end(Instant.parse(interval.get(1).toString()).toEpochMilli());
//        }
        
        //TODO: Figure out a way to know if time would be logical or grid

        // TODO find non-ad-hoc cases
//        if (collection.getString("id").equals("slovak_SK_v5_reference-points_EUNIS2012") || featureOnly) {
//            return gBuilder.build().withProjection(Projection.DEFAULT_PROJECTION_CODE).withTimeType("logical");
//        }
        return gBuilder.build().withProjection(Projection.DEFAULT_PROJECTION_CODE);
    }

    /**
     * Resolve the hrefs of the assets found against the document holding them: in static catalogs they are
     * often relative (e.g. <code>./boundaries.geojson</code>), and the asset is read from its href.
     *
     * @param assetInfo the assets found, assetId -> asset json.
     * @param documentUrl the address of the item or collection holding them.
     * @return the same object, with absolute hrefs.
     */
    private static JSONObject resolveAssetHrefs(JSONObject assetInfo, String documentUrl) {
        for (String key : assetInfo.keySet()) {
            JSONObject asset = assetInfo.optJSONObject(key);
            if (asset != null && asset.has("href")) {
                asset.put("href", STACUtils.resolveHref(documentUrl, asset.getString("href")));
            }
        }
        return assetInfo;
    }

    private static JSONObject findAsset(JSONObject assets, String assetId, Predicate<JSONObject> predicate) {
        if (assets == null) {
            return null;
        }

        if (assetId != null) {
            JSONObject asset = assets.optJSONObject(assetId);
            if (asset != null) {
            	JSONObject result = new JSONObject();
                result.put(assetId, asset);
                return result;
            } else {
            	return assets.keySet().stream()
                        .map(key -> {
                            JSONObject assetNode = assets.optJSONObject(key);
                            if (assetNode == null) {
                                return null;
                            }
                            if (!assetNode.has("eo:bands")) {
                                return null;
                            }
                            JSONArray bandsArray = assetNode.optJSONArray("eo:bands");
                            for (var bandObj:bandsArray) {
                            	JSONObject band = (JSONObject) bandObj;
                            	if (assetId.equals(band.get("name"))) {
                            		JSONObject result = new JSONObject();
                                    result.put(key, assetNode);
                                    return result;
                            	}
                            }
                            
                            return null;
                        })
                        .filter(Objects::nonNull)
                        .findFirst()
                        .orElse(null);
            }
        }

        if (predicate != null) {
            return assets.keySet().stream().map(key -> {
                JSONObject asset = assets.optJSONObject(key);
                if (asset == null || !predicate.test(asset)) {
                    return null;
                }
                JSONObject result = new JSONObject();
                result.put(key, asset);
                return result;
            }).filter(Objects::nonNull).findFirst().orElse(null);
        }

        return null;
    }

    /**
     * The search endpoint of the catalog of a collection, or of the collection itself. Empty for static catalogs.
     */
    private static Optional<String> findSearchEndpoint(String collectionUrl, JSONObject collection) {
        String catalogUrl = STACUtils.getCatalogUrl(collectionUrl, collection.getString("id"), collection);
        JSONObject catalogData = STACUtils.requestMetadata(catalogUrl, "catalog");
        return STACUtils.containsLinkTo(catalogData, "search")
                ? STACUtils.getLinkTo(catalogData, "search")
                : STACUtils.getLinkTo(collection, "search");
    }

    /**
     * Most items read from a static catalog to decide if a collection is a time series.
     */
    private static final int MAX_ITEMS_FOR_TIME_CHECK = 50;

    /**
     * Tells whether the items of a collection form a time series, that is whether at least two items have a
     * different time (<code>datetime</code>, or <code>start_datetime</code>/<code>end_datetime</code>).
     *
     * <p>The engine contextualizes a resource again at each time step only if its geometry has a grid time
     * dimension (see <code>Model.changesIn()</code>): without it a collection of e.g. monthly items gives a
     * single state in a temporal context, read from one item. The encoder already picks the item of each step.</p>
     *
     * <p>Static catalogs: up to {@value #MAX_ITEMS_FOR_TIME_CHECK} items linked from the collection are read,
     * stopping at the second distinct time (child catalogs are not followed). Searchable catalogs: the first page
     * of a search on the collection.</p>
     *
     * @param collectionUrl URL of the STAC collection
     * @param collection collection metadata as JSON
     * @return true if at least two items with a different time were found
     */
    public static boolean isTimeSeries(String collectionUrl, JSONObject collection) {
        Set<String> times = new HashSet<>();
        Optional<String> searchEndpoint = findSearchEndpoint(collectionUrl, collection);

        if (searchEndpoint.isEmpty()) {
            JSONArray links = collection.optJSONArray("links");
            if (links == null) {
                return false;
            }
            int read = 0;
            for (int i = 0; i < links.length() && read < MAX_ITEMS_FOR_TIME_CHECK; i++) {
                JSONObject link = links.optJSONObject(i);
                if (link == null || !"item".equalsIgnoreCase(link.optString("rel")) || !link.has("href")) {
                    continue;
                }
                read++;
                String itemUrl = STACUtils.resolveHref(collectionUrl, link.getString("href"));
                String time = readItemTime(STACUtils.requestMetadata(itemUrl, "feature"));
                if (time != null && times.add(time) && times.size() > 1) {
                    return true;
                }
            }
            return false;
        }

        JSONObject searchPayload = new JSONObject().put("limit", 100)
                .put("bbox", new JSONArray().put(-180.0).put(-90.0).put(180.0).put(90.0))
                .put("collections", new JSONArray().put(collection.getString("id")));
        HttpResponse<JsonNode> response = STACAccess.postJson(searchEndpoint.get(), searchPayload);
        if (!response.isSuccess()) {
            return false;
        }
        JSONArray features = response.getBody().getObject().optJSONArray("features");
        if (features == null) {
            return false;
        }
        for (int i = 0; i < features.length(); i++) {
            JSONObject feature = features.optJSONObject(i);
            String time = feature == null ? null : readItemTime(feature);
            if (time != null && times.add(time) && times.size() > 1) {
                return true;
            }
        }
        return false;
    }

    /**
     * The time of an item as a string key: <code>start_datetime/end_datetime</code> if both are set, otherwise
     * <code>datetime</code>. Null if the item has no time.
     */
    private static String readItemTime(JSONObject item) {
        JSONObject properties = item.optJSONObject("properties");
        if (properties == null) {
            return null;
        }
        String start = properties.optString("start_datetime", null);
        String end = properties.optString("end_datetime", null);
        if (start != null && end != null) {
            return start + "/" + end;
        }
        return properties.optString("datetime", null);
    }

    private static JSONObject readAssetInformationFromCollection(String collectionUrl, JSONObject collection, String assetId,
            Predicate<JSONObject> predicate) throws KlabResourceAccessException {
        if ((assetId == null) == (predicate == null)) {
            throw new KlabResourceAccessException("Exactly one of assetId or predicate must be provided");
        }
        String collectionId = collection.getString("id");
        Optional<String> searchEndpoint = findSearchEndpoint(collectionUrl, collection);

        // Static catalogs should have their assets on the Collection
        if (searchEndpoint.isEmpty()) {
            // Check the assets
            if (collection.has("assets")) {
                JSONObject assetInfo = findAsset(collection.optJSONObject("assets"), assetId, predicate);
                if (assetInfo != null) {
                    return resolveAssetHrefs(assetInfo, collectionUrl);
                }
            }
            // Try to get the assets from a link that has type `item`
            Optional<String> itemHref = STACUtils.getLinkTo(collection, "item");
            if (itemHref.isEmpty()) {
                throw new KlabResourceNotFoundException("Cannot find items at STAC collection \"" + collectionUrl + "\"");
            }
            String itemUrl = STACUtils.resolveHref(collectionUrl, itemHref.get());
            JSONObject itemData = STACUtils.requestMetadata(itemUrl, "feature");
            JSONObject assetInfo = findAsset(itemData.optJSONObject("assets"), assetId, predicate);
            if (assetInfo != null) {
                return resolveAssetHrefs(assetInfo, itemUrl);
            }
            throw new KlabResourceNotFoundException("Cannot find assets at STAC collection \"" + collectionUrl + "\"");
        }

        JSONObject searchPayload = new JSONObject().put("limit", 100)
                .put("bbox", new JSONArray().put(-180.0).put(-90.0).put(180.0).put(90.0))
                .put("collections", new JSONArray().put(collectionId));

        HttpResponse<JsonNode> response = STACAccess.postJson(searchEndpoint.get(), searchPayload);

        if (!response.isSuccess()) {
            throw new KlabResourceAccessException("Unable to import collection, Search failed"); 
        }

        JSONObject searchResponse = response.getBody().getObject();
        JSONArray features = searchResponse.optJSONArray("features");
        if (features == null || features.length() == 0) {
            throw new KlabResourceAccessException("No features were found in the collection to be imported");
        }

        for(int i = 0; i < features.length(); i++) {
            JSONObject feature = features.optJSONObject(i);
            if (feature == null) {
                continue;
            }

            JSONObject assetInfo = findAsset(feature.optJSONObject("assets"), assetId, predicate);
            if (assetInfo != null) {
                return assetInfo;
            }
        }
        if (assetId != null) {
            throw new KlabResourceAccessException("No asset with ID \"" + assetId + "\" was found in the collection");
        }

        throw new KlabResourceAccessException("No asset matching the predicate was found in the collection");
    }

    /**
     * Reads an asset from a STAC collection by asset key.
     *
     * @param collectionUrl URL of the STAC collection
     * @param collection collection metadata as JSON
     * @param assetId asset key to find inside each feature's assets object
     * @return a JSONObject containing one entry: assetId -> asset JSON object
     * @throws KlabResourceAccessException if the collection cannot be searched or no matching asset is found
     */
    public static JSONObject readAssetInformationFromCollection(String collectionUrl, JSONObject collection, String assetId)
            throws KlabResourceAccessException {
        return readAssetInformationFromCollection(collectionUrl, collection, assetId, null);
    }

    /**
     * Reads the first asset in a STAC collection whose asset JSON object matches the predicate.
     *
     * @param collectionUrl URL of the STAC collection
     * @param collection collection metadata as JSON
     * @param predicate predicate evaluated against each asset JSON object
     * @return a JSONObject containing one entry: assetId -> asset JSON object
     * @throws KlabResourceAccessException if the collection cannot be searched or no matching asset is found
     */
    public static JSONObject readAssetInformationFromCollection(String collectionUrl, JSONObject collection,
            Predicate<JSONObject> predicate) throws KlabResourceAccessException {
        return readAssetInformationFromCollection(collectionUrl, collection, null, predicate);
    }
}
