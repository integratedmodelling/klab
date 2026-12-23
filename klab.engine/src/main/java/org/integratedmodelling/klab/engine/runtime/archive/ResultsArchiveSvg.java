package org.integratedmodelling.klab.engine.runtime.archive;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

/**
 * Draws a GeoJSON file as a plain SVG map, for the previews of vector observations in a results
 * archive. There is no basemap and a single style: it is only meant to show what was computed.
 * <p>
 * To keep the SVG small whatever the input, coordinates are snapped to a pixel grid and points that
 * fall on the same grid cell as the previous one are dropped; features smaller than a cell become a
 * dot. If the result is still above {@link #MAX_POINTS} the grid is made coarser, and at the
 * coarsest grid drawing stops at the budget and the preview is marked as truncated. Files above
 * {@link #MAX_FILE_SIZE} are not read at all.
 */
class ResultsArchiveSvg {

    /** GeoJSON files larger than this are not previewed: parsing them would take too much memory. */
    static final long MAX_FILE_SIZE = 64L * 1024 * 1024;
    /** Maximum number of vertices written to the SVG. */
    static final int MAX_POINTS = 150_000;

    /** Size of the longest side, in pixels. */
    private static final int SIZE = 800;
    /** Grid cells tried in turn, in pixels: the first that fits the budget is used. */
    private static final double[] GRIDS = {0.5, 1, 2, 4};

    static class Result {
        int features;
        int drawn;
        int points;
        double grid;
        boolean truncated;
        String message;
    }

    private final JsonNode root;
    private final boolean geographic;

    private double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY;
    private double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
    private double scaleX, scaleY;
    private int width, height;

    // per-pass state
    private double grid;
    private int points;
    private boolean full;
    private StringBuilder polygons, lines, dots;

    private ResultsArchiveSvg(JsonNode root, boolean geographic) {
        this.root = root;
        this.geographic = geographic;
    }

    /**
     * Write the SVG for the passed GeoJSON file. Returns null if nothing was written, with the
     * reason in the result's message.
     *
     * @param geographic true if the coordinates are degrees: longitudes are then scaled by the
     *        cosine of the mean latitude so that the map is not stretched
     */
    static Result write(File geojson, File svg, boolean geographic) throws IOException {

        Result ret = new Result();
        if (geojson.length() > MAX_FILE_SIZE) {
            ret.message = "the GeoJSON is larger than " + (MAX_FILE_SIZE / (1024 * 1024)) + " MB";
            return ret;
        }

        ResultsArchiveSvg writer = new ResultsArchiveSvg(new ObjectMapper().readTree(geojson), geographic);
        String content = writer.render(ret);
        if (content == null) {
            return ret;
        }
        Files.write(svg.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return ret;
    }

    private String render(Result result) {

        JsonNode features = root.path("features");
        if (!features.isArray()) {
            // a bare geometry or a single feature
            features = new ObjectMapper().createArrayNode().add(root);
        }
        result.features = features.size();

        for (JsonNode feature : features) {
            bounds(geometry(feature).path("coordinates"));
            for (JsonNode g : geometry(feature).path("geometries")) {
                bounds(g.path("coordinates"));
            }
        }
        if (minX > maxX) {
            result.message = "no coordinates in the GeoJSON";
            return null;
        }

        double spanX = maxX - minX, spanY = maxY - minY;
        double aspect = geographic ? Math.cos(Math.toRadians((minY + maxY) / 2)) : 1;
        if (aspect < 0.01) {
            aspect = 0.01;
        }
        // single points or lines along an axis: give them some room
        double pad = Math.max(spanX * aspect, spanY) * 0.02;
        if (pad == 0) {
            pad = geographic ? 0.01 : 100;
        }
        minX -= pad / aspect;
        maxX += pad / aspect;
        minY -= pad;
        maxY += pad;
        spanX = (maxX - minX) * aspect;
        spanY = maxY - minY;
        double unit = Math.max(spanX, spanY) / SIZE;
        width = (int) Math.max(1, Math.round(spanX / unit));
        height = (int) Math.max(1, Math.round(spanY / unit));
        scaleX = aspect / unit;
        scaleY = 1 / unit;

        for (double g : GRIDS) {
            pass(features, g, false, result);
            if (!full) {
                break;
            }
        }
        if (full) {
            // still too many at the coarsest grid: draw up to the budget and say so
            pass(features, GRIDS[GRIDS.length - 1], true, result);
            result.truncated = true;
        }

        StringBuilder svg = new StringBuilder(polygons.length() + lines.length() + dots.length() + 600);
        svg.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(width).append("\" height=\"")
                .append(height).append("\" viewBox=\"0 0 ").append(width).append(' ').append(height).append("\">\n");
        svg.append("<g fill=\"#3b7dd8\" fill-opacity=\"0.35\" stroke=\"#1f4f99\" stroke-width=\"0.8\" "
                + "fill-rule=\"evenodd\" stroke-linejoin=\"round\">\n")
                .append(polygons).append("</g>\n");
        svg.append("<g fill=\"none\" stroke=\"#1f4f99\" stroke-width=\"1.2\" stroke-linejoin=\"round\" "
                + "stroke-linecap=\"round\">\n").append(lines).append("</g>\n");
        svg.append("<g fill=\"#c0392b\" stroke=\"#fff\" stroke-width=\"0.6\">\n").append(dots).append("</g>\n");
        svg.append("</svg>\n");
        return svg.toString();
    }

    private void pass(JsonNode features, double grid, boolean truncate, Result result) {
        this.grid = grid;
        this.points = 0;
        this.full = false;
        this.polygons = new StringBuilder();
        this.lines = new StringBuilder();
        this.dots = new StringBuilder();
        int drawn = 0;
        for (JsonNode feature : features) {
            if (full) {
                if (!truncate) {
                    return;
                }
                break;
            }
            JsonNode geometry = geometry(feature);
            boolean any = draw(geometry);
            // GeometryCollection
            for (JsonNode g : geometry.path("geometries")) {
                any |= draw(g);
            }
            if (any) {
                drawn++;
            }
        }
        result.drawn = drawn;
        result.points = points;
        result.grid = grid;
    }

    /*
     * ------------------------------------------------------------------ geometries
     */

    private static JsonNode geometry(JsonNode feature) {
        return "Feature".equals(feature.path("type").asText()) ? feature.path("geometry") : feature;
    }

    private boolean draw(JsonNode geometry) {
        JsonNode c = geometry.path("coordinates");
        switch (geometry.path("type").asText()) {
        case "Point":
            return dot(c);
        case "MultiPoint": {
            boolean ret = false;
            for (JsonNode p : c) {
                ret |= dot(p);
            }
            return ret;
        }
        case "LineString":
            return path(lines, single(c), false);
        case "MultiLineString":
            return path(lines, c, false);
        case "Polygon":
            return path(polygons, c, true);
        case "MultiPolygon": {
            // one path per feature, so that holes and parts share the even-odd fill
            ArrayNode rings = new ObjectMapper().createArrayNode();
            for (JsonNode polygon : c) {
                for (JsonNode ring : polygon) {
                    rings.add(ring);
                }
            }
            return path(polygons, rings, true);
        }
        default:
            return false;
        }
    }

    private static JsonNode single(JsonNode line) {
        return new ObjectMapper().createArrayNode().add(line);
    }

    private boolean dot(JsonNode p) {
        if (p.size() < 2 || !budget(1)) {
            return false;
        }
        dots.append("<circle cx=\"").append(fmt(x(p))).append("\" cy=\"").append(fmt(y(p))).append("\" r=\"3\"/>\n");
        return true;
    }

    /**
     * Write the passed parts (rings or lines) as one path. Points snapped to the grid cell of the
     * previous point are dropped; a part that collapses to a single cell becomes a dot.
     */
    private boolean path(StringBuilder out, JsonNode parts, boolean closed) {

        StringBuilder d = new StringBuilder();
        int count = 0;
        Double firstX = null, firstY = null;

        for (JsonNode part : parts) {
            double lastX = Double.NaN, lastY = Double.NaN;
            int kept = 0;
            int start = d.length();
            for (JsonNode p : part) {
                if (p.size() < 2) {
                    continue;
                }
                double x = snap(x(p)), y = snap(y(p));
                if (x == lastX && y == lastY) {
                    continue;
                }
                d.append(kept == 0 ? 'M' : 'L').append(fmt(x)).append(' ').append(fmt(y));
                lastX = x;
                lastY = y;
                if (firstX == null) {
                    firstX = x;
                    firstY = y;
                }
                kept++;
            }
            if (kept < (closed ? 3 : 2)) {
                // smaller than a grid cell: drop it here, and draw a dot below if nothing else is left
                d.setLength(start);
                continue;
            }
            if (closed) {
                d.append('Z');
            }
            count += kept;
        }

        if (count == 0) {
            if (firstX == null || !budget(1)) {
                return false;
            }
            out.append("<rect x=\"").append(fmt(firstX - 0.75)).append("\" y=\"").append(fmt(firstY - 0.75))
                    .append("\" width=\"1.5\" height=\"1.5\"/>\n");
            return true;
        }
        if (!budget(count)) {
            return false;
        }
        out.append("<path d=\"").append(d).append("\"/>\n");
        return true;
    }

    private boolean budget(int n) {
        if (points + n > MAX_POINTS) {
            full = true;
            return false;
        }
        points += n;
        return true;
    }

    private void bounds(JsonNode c) {
        if (!c.isArray() || c.size() == 0) {
            return;
        }
        if (c.get(0).isNumber()) {
            if (c.size() >= 2) {
                double x = c.get(0).asDouble(), y = c.get(1).asDouble();
                if (Double.isFinite(x) && Double.isFinite(y)) {
                    minX = Math.min(minX, x);
                    maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y);
                    maxY = Math.max(maxY, y);
                }
            }
            return;
        }
        for (JsonNode child : c) {
            bounds(child);
        }
    }

    private double x(JsonNode p) {
        return (p.get(0).asDouble() - minX) * scaleX;
    }

    private double y(JsonNode p) {
        // SVG y grows downwards
        return (maxY - p.get(1).asDouble()) * scaleY;
    }

    private double snap(double v) {
        return Math.round(v / grid) * grid;
    }

    private static String fmt(double v) {
        long r = Math.round(v * 10);
        if (r % 10 == 0) {
            return Long.toString(r / 10);
        }
        return (r < 0 && r > -10 ? "-" : "") + (r / 10) + "." + Math.abs(r % 10);
    }
}
