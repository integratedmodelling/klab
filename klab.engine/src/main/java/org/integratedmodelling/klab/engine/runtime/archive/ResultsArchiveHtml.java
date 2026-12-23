package org.integratedmodelling.klab.engine.runtime.archive;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.integratedmodelling.klab.api.documentation.IReport.View;
import org.integratedmodelling.klab.documentation.Report;
import org.integratedmodelling.klab.rest.DocumentationNode;

/**
 * Renders a human-readable index.html for a results archive, built from the manifest and the report
 * views. It is a convenience for looking at what an archive contains: tools should use manifest.json
 * and the raw JSON report views instead. All links are relative, so the page works once the archive
 * is unzipped.
 */
class ResultsArchiveHtml {

    private final Map<String, Object> manifest;
    private final Map<View, List<DocumentationNode>> views;
    private final Report report;
    private final Map<String, Map<String, Object>> observationsById = new HashMap<>();
    private final StringBuilder out = new StringBuilder();

    /*
     * Numbers of figures, tables and references in order of appearance in the report, to replace
     * the LINK/{type}/{id}/ anchors that the engine leaves for the client (see
     * Report.ANCHOR_PATTERN) as the explorer does.
     */
    private final Map<String, Integer> figureNumbers = new HashMap<>();
    private final Map<String, Integer> tableNumbers = new HashMap<>();
    private final Map<String, Integer> referenceNumbers = new HashMap<>();
    private static final Pattern ANCHOR = Pattern.compile("LINK/([A-Za-z]+)/([^/\\s]+)/");

    ResultsArchiveHtml(Map<String, Object> manifest, Map<View, List<DocumentationNode>> views, Report report) {
        this.manifest = manifest;
        this.views = views;
        this.report = report;
        for (Map<String, Object> o : list(manifest.get("observations"))) {
            if (o.get("id") != null) {
                observationsById.put(o.get("id").toString(), o);
            }
        }
        List<DocumentationNode> reportNodes = views.get(View.REPORT);
        if (reportNodes != null) {
            for (DocumentationNode node : reportNodes) {
                number(node);
            }
        }
    }

    private void number(DocumentationNode node) {
        if (node == null || node.getType() == null || node.getId() == null) {
            return;
        }
        if (node.getBodyText() != null) {
            // references are numbered by first citation in the text, before the bibliography lists them
            Matcher m = ANCHOR.matcher(node.getBodyText());
            while (m.find()) {
                if ("Reference".equals(m.group(1)) || "Citation".equals(m.group(1))) {
                    referenceNumbers.putIfAbsent(m.group(2), referenceNumbers.size() + 1);
                }
            }
        }
        switch (node.getType()) {
        case Figure:
            figureNumbers.putIfAbsent(node.getId(), figureNumbers.size() + 1);
            break;
        case Table:
            tableNumbers.putIfAbsent(node.getId(), tableNumbers.size() + 1);
            break;
        case Reference:
        case Citation:
            referenceNumbers.putIfAbsent(node.getId(), referenceNumbers.size() + 1);
            break;
        default:
            break;
        }
        for (DocumentationNode child : node.getChildren()) {
            number(child);
        }
    }

    /**
     * Replace the anchors left in the report text with numbered links. An anchor to something that
     * is not in the report is replaced by its id, so that no raw anchor is ever shown.
     */
    private String resolveAnchors(String html) {
        if (html == null || !html.contains("LINK/")) {
            return html;
        }
        Matcher m = ANCHOR.matcher(html);
        StringBuilder ret = new StringBuilder();
        while (m.find()) {
            String type = m.group(1), id = m.group(2), replacement;
            if ("Figure".equals(type) && figureNumbers.containsKey(id)) {
                replacement = "<a href=\"#" + anchorId("fig", id) + "\">Figure " + figureNumbers.get(id) + "</a>";
            } else if ("Table".equals(type) && tableNumbers.containsKey(id)) {
                replacement = "<a href=\"#" + anchorId("tab", id) + "\">table " + tableNumbers.get(id) + "</a>";
            } else if (("Reference".equals(type) || "Citation".equals(type)) && referenceNumbers.containsKey(id)) {
                replacement = "<a href=\"#" + anchorId("ref", id) + "\">[" + referenceNumbers.get(id) + "]</a>";
            } else {
                replacement = esc(id);
            }
            m.appendReplacement(ret, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(ret);
        return ret.toString();
    }

    private static String anchorId(String prefix, String id) {
        return prefix + "-" + id.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    String render() {

        Map<String, Object> context = map(manifest.get("context"));
        String name = str(context.get("name"));

        out.append("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n");
        out.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n");
        out.append("<title>").append(esc("k.LAB results: " + name)).append("</title>\n");
        out.append("<style>").append(CSS).append("</style>\n</head>\n<body>\n");

        out.append("<header><h1>").append(esc(name)).append("</h1>\n<p class=\"meta\">")
                .append(esc(str(context.get("observable")))).append(" &middot; context ")
                .append(esc(str(context.get("id")))).append(" &middot; archived ").append(esc(str(manifest.get("created"))))
                .append(" &middot; k.LAB ").append(esc(str(manifest.get("klabVersion")))).append("</p>\n");
        out.append("<nav><a href=\"#dataflow\">Dataflow</a> <a href=\"#observations\">Observations</a> "
                + "<a href=\"#report\">Report</a> "
                + "<a href=\"#models\">Models</a> <a href=\"#resources\">Resources</a> "
                + "<a href=\"#files\">Files</a></nav></header>\n<main>\n");

        renderWarnings();
        renderDataflow();
        renderObservations();
        renderReport();
        renderNodes("models", "Models", views.get(View.MODELS));
        renderNodes("resources", "Resources", views.get(View.RESOURCES));
        renderNodes("tables", "Tables", views.get(View.TABLES));
        renderFiles();

        out.append("</main>\n</body>\n</html>\n");
        return out.toString();
    }

    /*
     * ------------------------------------------------------------------ sections
     */

    private void renderWarnings() {
        List<Object> warnings = rawList(manifest.get("warnings"));
        if (warnings.isEmpty()) {
            return;
        }
        out.append("<section class=\"warnings\"><h2>Warnings</h2><ul>\n");
        for (Object w : warnings) {
            out.append("<li>").append(esc(str(w))).append("</li>\n");
        }
        out.append("</ul></section>\n");
    }

    /*
     * observation ids in the order the dataflow tree shows them, and the alias each is known by
     */
    private final List<String> treeOrder = new ArrayList<>();
    private final Map<String, String> aliases = new HashMap<>();

    private void renderDataflow() {
        out.append("<section id=\"dataflow\"><h2>Dataflow</h2>\n");
        List<Map<String, Object>> roots = list(manifest.get("dataflowTree"));
        if (roots.isEmpty()) {
            out.append("<p class=\"empty\">No dataflow structure available.</p>\n");
        } else {
            out.append("<p class=\"hint\">Each observation is computed from the ones nested under it. "
                    + "<span class=\"ref-mark\">&#8634;</span> marks an input that was already computed elsewhere "
                    + "in the tree. Full source in ").append(link(str(manifest.get("dataflow")))).append(".</p>\n");
            out.append("<ul class=\"tree\">\n");
            for (Map<String, Object> node : roots) {
                renderTreeNode(node);
            }
            out.append("</ul>\n");
        }
        out.append("</section>\n");
    }

    private void renderTreeNode(Map<String, Object> node) {

        String observation = node.get("observation") == null ? null : str(node.get("observation"));
        boolean reference = Boolean.TRUE.equals(node.get("reference"));
        List<Map<String, Object>> children = list(node.get("children"));
        if (observation != null && !reference && !treeOrder.contains(observation)) {
            treeOrder.add(observation);
            if (node.get("alias") != null) {
                aliases.put(observation, str(node.get("alias")));
            }
        }

        out.append("<li class=\"").append(reference ? "ref" : "computed").append("\">");
        out.append("<div class=\"tree-node\">");
        String preview = observation == null ? null : lastPreview(observation);
        if (preview != null && !reference) {
            out.append("<a href=\"#obs-").append(esc(observation)).append("\"><img class=\"thumb\" loading=\"lazy\" src=\"")
                    .append(esc(preview)).append("\" alt=\"\"></a>");
        }
        out.append("<div>");
        if (reference) {
            out.append("<span class=\"ref-mark\" title=\"already computed\">&#8634;</span> ");
        }
        String title = node.get("alias") != null ? str(node.get("alias")) : str(node.get("name"));
        if (observation != null) {
            out.append("<a class=\"node-name\" href=\"#obs-").append(esc(observation)).append("\">").append(esc(title))
                    .append("</a>");
        } else {
            out.append("<span class=\"node-name\">").append(esc(title)).append("</span>");
        }
        out.append("<div class=\"node-meta\">").append(esc(str(node.get("observable"))));
        if (!reference && node.get("model") != null) {
            out.append(" &middot; model ").append(esc(str(node.get("model"))));
        }
        out.append("</div>");
        if (!reference) {
            for (Object c : rawList(node.get("computations"))) {
                out.append("<div class=\"node-computation\">").append(esc(str(c))).append("</div>");
            }
        }
        out.append("</div></div>");

        if (!children.isEmpty()) {
            out.append("\n<ul>\n");
            for (Map<String, Object> child : children) {
                renderTreeNode(child);
            }
            out.append("</ul>\n");
        }
        out.append("</li>\n");
    }

    /**
     * The preview of the last slice of an observation: the state as it was at the end of the run.
     */
    private String lastPreview(String observationId) {
        Map<String, Object> observation = observationsById.get(observationId);
        String ret = null;
        if (observation != null) {
            for (Map<String, Object> f : list(observation.get("files"))) {
                if (f.get("preview") != null) {
                    ret = str(f.get("preview"));
                }
            }
        }
        return ret;
    }

    private void renderObservations() {
        out.append("<section id=\"observations\"><h2>Observations</h2>\n");
        List<Map<String, Object>> observations = new ArrayList<>(list(manifest.get("observations")));
        if (observations.isEmpty()) {
            out.append("<p class=\"empty\">No observations in this context.</p>\n");
        }
        // same order as the dataflow tree; anything not in the tree goes last
        observations.sort((a, b) -> Integer.compare(treeIndex(a), treeIndex(b)));
        for (Map<String, Object> o : observations) {
            String id = str(o.get("id"));
            out.append("<article class=\"observation\" id=\"obs-").append(esc(id)).append("\">\n");
            out.append("<h3>").append(esc(aliases.containsKey(id) ? aliases.get(id) : str(o.get("name"))))
                    .append("</h3>\n<dl>");
            field("Observable", o.get("observable"));
            field("Actuator", o.get("actuator"));
            field("Model", o.get("model"));
            if (o.get("kim") != null) {
                out.append("<dt>Source</dt><dd>").append(link(str(o.get("kim")))).append("</dd>");
            }
            field("Skipped", o.get("skipped"));
            field("Error", o.get("error"));
            out.append("</dl>\n");

            List<Map<String, Object>> files = list(o.get("files"));
            if (!files.isEmpty()) {
                out.append("<div class=\"slices\">\n");
                for (Map<String, Object> f : files) {
                    renderFile(f);
                }
                out.append("</div>\n");
            }
            out.append("</article>\n");
        }
        out.append("</section>\n");
    }

    private int treeIndex(Map<String, Object> observation) {
        int i = treeOrder.indexOf(str(observation.get("id")));
        return i < 0 ? Integer.MAX_VALUE : i;
    }

    private void renderFile(Map<String, Object> f) {
        String label = Boolean.TRUE.equals(f.get("initialization")) ? "initialization"
                : (f.get("startTime") != null ? str(f.get("startTime")) : "");
        out.append("<figure class=\"slice\">");
        if (f.get("preview") != null) {
            out.append("<a href=\"").append(esc(str(f.get("preview")))).append("\"><img loading=\"lazy\" src=\"")
                    .append(esc(str(f.get("preview")))).append("\" alt=\"").append(esc(label)).append("\"></a>");
        }
        out.append("<figcaption>");
        if (!label.isEmpty()) {
            out.append("<strong>").append(esc(label)).append("</strong>");
            if (f.get("endTime") != null) {
                out.append(" &rarr; ").append(esc(str(f.get("endTime"))));
            }
            out.append("<br>");
        }
        Map<String, Object> statistics = map(f.get("statistics"));
        String unit = statistics.get("unit") == null ? "" : " " + esc(str(statistics.get("unit")));
        if (Boolean.TRUE.equals(statistics.get("singleValued")) && statistics.get("min") != null) {
            // renders blank: there is no range to color, so the value is all there is to see
            out.append("<div class=\"constant\">");
            if (statistics.get("previewColor") != null) {
                out.append("<span class=\"swatch\" style=\"background:").append(esc(str(statistics.get("previewColor"))))
                        .append("\"></span> ");
            }
            out.append("Constant value: <strong>").append(number(statistics.get("min"))).append(unit)
                    .append("</strong><br><span>the same in every cell, so the map is shown in one color</span></div>");
        } else {
            renderLegend(map(f.get("legend")));
            if (statistics.get("min") != null && statistics.get("max") != null) {
                out.append("<div class=\"stats\">").append(number(statistics.get("min"))).append(" &ndash; ")
                        .append(number(statistics.get("max"))).append(unit);
                if (statistics.get("mean") != null) {
                    out.append(", mean ").append(number(statistics.get("mean")));
                }
                out.append("</div>");
            }
        }
        Map<String, Object> previewInfo = map(f.get("previewInfo"));
        if (Boolean.TRUE.equals(previewInfo.get("truncated"))) {
            out.append("<em>Preview incomplete: ").append(esc(str(previewInfo.get("drawn")))).append(" of ")
                    .append(esc(str(previewInfo.get("features")))).append(" features drawn.</em><br>");
        } else if (previewInfo.get("features") != null) {
            out.append(esc(str(previewInfo.get("features")))).append(" features<br>");
        }
        out.append(link(str(f.get("path"))));
        for (Object s : rawList(f.get("sidecars"))) {
            out.append(" ").append(link(str(s)));
        }
        out.append("</figcaption></figure>\n");
    }

    private void renderLegend(Map<String, Object> legend) {
        List<Object> colors = rawList(legend.get("colors"));
        if (colors.isEmpty()) {
            return;
        }
        List<Object> labels = rawList(legend.get("labels"));
        List<Object> range = rawList(legend.get("range"));
        if (!labels.isEmpty() && labels.size() == colors.size() && colors.size() <= 20) {
            out.append("<ul class=\"legend\">");
            for (int i = 0; i < colors.size(); i++) {
                out.append("<li><span class=\"swatch\" style=\"background:").append(esc(str(colors.get(i))))
                        .append("\"></span>").append(esc(str(labels.get(i)))).append("</li>");
            }
            out.append("</ul>");
        } else {
            out.append("<div class=\"ramp\" style=\"background:linear-gradient(to right");
            for (Object c : colors) {
                out.append(",").append(esc(str(c)));
            }
            out.append(")\"></div>");
            if (range.size() == 2) {
                out.append("<div class=\"ramp-labels\"><span>").append(esc(str(range.get(0)))).append("</span><span>")
                        .append(esc(str(range.get(1)))).append("</span></div>");
            }
        }
    }

    private void renderReport() {
        out.append("<section id=\"report\"><h2>Report</h2>\n");
        List<DocumentationNode> nodes = views.get(View.REPORT);
        if (nodes == null || nodes.isEmpty()) {
            out.append("<p class=\"empty\">The report is empty: no documentation templates were used in this run.</p>\n");
        } else {
            for (DocumentationNode node : nodes) {
                renderNode(node, 3);
            }
        }
        out.append("</section>\n");
    }

    private void renderNodes(String id, String title, List<DocumentationNode> nodes) {
        out.append("<section id=\"").append(id).append("\"><h2>").append(title).append("</h2>\n");
        if (nodes == null || nodes.isEmpty()) {
            out.append("<p class=\"empty\">None recorded in the report.</p>\n");
        } else {
            for (DocumentationNode node : nodes) {
                renderNode(node, 3);
            }
        }
        out.append("</section>\n");
    }

    private void renderFiles() {
        out.append("<section id=\"files\"><h2>Files</h2>\n<ul>\n");
        out.append("<li>").append(link("manifest.json")).append(" &mdash; links between all files</li>\n");
        out.append("<li>").append(link(str(manifest.get("dataflow")))).append(" &mdash; dataflow</li>\n");
        for (Map<String, Object> k : list(manifest.get("kim"))) {
            out.append("<li>").append(k.get("path") == null ? esc(str(k.get("namespace"))) : link(str(k.get("path"))))
                    .append(" &mdash; namespace ").append(esc(str(k.get("namespace")))).append(" (")
                    .append(esc(str(k.get("source")))).append(")</li>\n");
        }
        Map<String, Object> documentation = map(manifest.get("documentation"));
        for (Map<String, Object> v : list(documentation.get("report"))) {
            out.append("<li>").append(link(str(v.get("path")))).append(" &mdash; report view ")
                    .append(esc(str(v.get("view")))).append("</li>\n");
        }
        for (Map<String, Object> p : list(documentation.get("projects"))) {
            out.append("<li>Documentation of project ").append(esc(str(p.get("project")))).append("<ul>\n");
            // many files have the same name: label them with their path in the project's documentation
            String prefix = str(p.get("path")) + "/";
            for (Object f : rawList(p.get("files"))) {
                String path = str(f);
                String label = path.startsWith(prefix) ? path.substring(prefix.length()) : path;
                out.append("<li><a href=\"").append(esc(path)).append("\">").append(esc(label)).append("</a></li>\n");
            }
            out.append("</ul></li>\n");
        }
        out.append("</ul></section>\n");
    }

    /*
     * ------------------------------------------------------------------ documentation nodes
     */

    private void renderNode(DocumentationNode node, int level) {

        if (node == null || node.getType() == null) {
            return;
        }
        int h = Math.min(level, 6);

        switch (node.getType()) {
        case Paragraph:
            if (node.getBodyText() != null && !node.getBodyText().isBlank()) {
                out.append("<div class=\"paragraph\">").append(markdown(node.getBodyText())).append("</div>\n");
            }
            break;
        case Figure:
            renderFigure(node);
            break;
        case Table:
            renderTable(node);
            break;
        case Model:
            renderModel(node, h);
            break;
        case Resource:
            renderResource(node, h);
            break;
        case Reference:
        case Citation:
            renderReference(node);
            break;
        case Link:
        case Anchor:
            if (node.getBodyText() != null) {
                out.append("<span>").append(esc(node.getBodyText())).append("</span>");
            }
            break;
        default:
            // sections, the report itself, views and charts: title, any text, then the children
            if (node.getTitle() != null) {
                out.append("<h").append(h).append(">").append(esc(node.getTitle())).append("</h").append(h).append(">\n");
            }
            if (node.getSection() != null && node.getSection().getText() != null) {
                out.append("<div class=\"paragraph\">").append(markdown(node.getSection().getText())).append("</div>\n");
            }
            if (node.getBodyText() != null && !node.getBodyText().isBlank()) {
                out.append("<div class=\"paragraph\">").append(markdown(node.getBodyText())).append("</div>\n");
            }
            break;
        }

        List<DocumentationNode> children = new ArrayList<>(node.getChildren());
        if (!children.isEmpty() && children.stream().allMatch(c -> referenceNumbers.containsKey(c.getId()))) {
            // a bibliography: list it in citation order, so that the numbers go up
            children.sort((a, b) -> Integer.compare(referenceNumbers.get(a.getId()), referenceNumbers.get(b.getId())));
        }
        for (DocumentationNode child : children) {
            renderNode(child, level + 1);
        }
    }

    private void renderFigure(DocumentationNode node) {
        DocumentationNode.Figure figure = node.getFigure();
        out.append("<figure class=\"report-figure\" id=\"").append(anchorId("fig", str(node.getId()))).append("\">");
        String preview = figure == null || figure.getObservationId() == null ? null
                : lastPreview(figure.getObservationId());
        if (preview != null) {
            out.append("<a href=\"#obs-").append(esc(figure.getObservationId())).append("\"><img src=\"")
                    .append(esc(preview)).append("\" alt=\"\"></a>");
        } else {
            out.append("<p class=\"empty\">No preview available for this figure.</p>");
        }
        String caption = figure == null ? node.getTitle()
                : (figure.getCaption() != null ? figure.getCaption() : figure.getLabel());
        Integer number = figureNumbers.get(node.getId());
        if (caption != null || number != null) {
            out.append("<figcaption>");
            if (number != null) {
                out.append("<strong>Figure ").append(number).append(caption == null ? "" : ".").append("</strong> ");
            }
            if (caption != null) {
                out.append(inline(markdown(caption)));
            }
            out.append("</figcaption>");
        }
        out.append("</figure>\n");
    }

    private void renderTable(DocumentationNode node) {
        DocumentationNode.Table table = node.getTable();
        Integer number = tableNumbers.get(node.getId());
        out.append("<h4 id=\"").append(anchorId("tab", str(node.getId()))).append("\">");
        if (number != null) {
            out.append("Table ").append(number).append(node.getTitle() == null ? "" : ". ");
        }
        out.append(esc(node.getTitle())).append("</h4>\n");
        if (table == null) {
            return;
        }
        out.append("<div class=\"table-wrap\"><table>\n");
        // tables may have one level of column groups: flatten them into the leaf columns
        List<DocumentationNode.Table.Column> leaves = new ArrayList<>();
        out.append("<thead><tr>");
        for (DocumentationNode.Table.Column column : table.getColumns()) {
            if (column.getColumns() != null && !column.getColumns().isEmpty()) {
                for (DocumentationNode.Table.Column sub : column.getColumns()) {
                    leaves.add(sub);
                    out.append("<th>").append(esc(str(column.getTitle()) + " / " + str(sub.getTitle()))).append("</th>");
                }
            } else {
                leaves.add(column);
                out.append("<th>").append(esc(str(column.getTitle()))).append("</th>");
            }
        }
        out.append("</tr></thead>\n<tbody>\n");
        for (Map<String, String> row : table.getRows()) {
            out.append("<tr>");
            for (DocumentationNode.Table.Column column : leaves) {
                out.append("<td>").append(esc(str(row.get(column.getId())))).append("</td>");
            }
            out.append("</tr>\n");
        }
        out.append("</tbody></table></div>\n");
    }

    private void renderModel(DocumentationNode node, int h) {
        DocumentationNode.Model model = node.getModel();
        out.append("<article class=\"node\"><h").append(h).append(">")
                .append(esc(model != null && model.getTitle() != null ? model.getTitle() : str(node.getTitle())))
                .append("</h").append(h).append(">\n");
        if (model != null) {
            out.append("<dl>");
            field("Id", node.getId());
            html("Description", model.getDescription());
            html("Namespace", model.getNamespaceDescription());
            html("Observable", model.getObservableDescription());
            html("Access", model.getAccessDescription());
            field("Semantics", join(model.getObservableSemantics()));
            field("Dependencies", join(model.getDependencySemantics()));
            out.append("</dl>\n");
            if (model.getSourceCode() != null) {
                out.append("<details><summary>Source code</summary><pre>").append(esc(model.getSourceCode()))
                        .append("</pre></details>\n");
            }
        }
        out.append("</article>\n");
    }

    private void renderResource(DocumentationNode node, int h) {
        DocumentationNode.Resource resource = node.getResource();
        // resources often lack a title, and sometimes the id too: the node id is the URN
        String urn = resource != null && !blank(resource.getResourceId()) ? resource.getResourceId() : node.getId();
        String title = !blank(node.getTitle()) ? node.getTitle() : urn;
        out.append("<article class=\"node\"><h").append(h).append(">").append(esc(title)).append("</h").append(h)
                .append(">\n");
        out.append("<dl>");
        int empty = out.length();
        if (!str(title).equals(urn)) {
            field("URN", urn);
        }
        if (resource != null) {
            html("Description", resource.getResourceDescription());
            html("Catalog", resource.getCatalogDescription());
            html("Access", resource.getAccessDescription());
            html("Originator", resource.getOriginatorDescription());
            html("Time", resource.getTimeDescription());
            field("Authors", join(resource.getAuthors()));
            field("Keywords", join(resource.getKeywords()));
            field("Reference", resource.getBibliographicReference());
            field("Adapter", resource.getAdapterId());
            field("Version", resource.getResourceVersion());
            List<String> urls = new ArrayList<>();
            for (String url : resource.getUrls()) {
                if (!blank(url)) {
                    urls.add(url.trim());
                }
            }
            if (!urls.isEmpty()) {
                out.append("<dt>Links</dt><dd>");
                for (String url : urls) {
                    out.append("<a href=\"").append(esc(url)).append("\">").append(esc(url)).append("</a> ");
                }
                out.append("</dd>");
            }
        }
        if (out.length() == empty) {
            out.append("<dd class=\"empty\">No metadata recorded for this resource.</dd>");
        }
        out.append("</dl>\n</article>\n");
    }

    private void renderReference(DocumentationNode node) {
        DocumentationNode.Reference reference = node.getReference();
        String text = reference != null && reference.getCitations().get("default") != null
                ? reference.getCitations().get("default")
                : (node.getBodyText() != null ? node.getBodyText() : node.getTitle());
        if (text == null) {
            return;
        }
        Integer number = referenceNumbers.get(node.getId());
        out.append("<div class=\"reference\" id=\"").append(anchorId("ref", str(node.getId()))).append("\">");
        if (number != null) {
            out.append("<span class=\"ref-number\">[").append(number).append("]</span> ");
        }
        out.append(inline(markdown(text)));
        if (reference != null && reference.getDoiUrl() != null) {
            out.append(" <a href=\"").append(esc(reference.getDoiUrl())).append("\">").append(esc(reference.getDoiUrl()))
                    .append("</a>");
        }
        out.append("</div>\n");
    }

    /*
     * ------------------------------------------------------------------ helpers
     */

    private void field(String label, Object value) {
        if (value != null && !value.toString().isBlank()) {
            out.append("<dt>").append(esc(label)).append("</dt><dd>").append(esc(value.toString())).append("</dd>");
        }
    }

    private void html(String label, String markdown) {
        if (markdown != null && !markdown.isBlank()) {
            out.append("<dt>").append(esc(label)).append("</dt><dd>").append(markdown(markdown)).append("</dd>");
        }
    }

    /**
     * Report text is markdown written by model authors, and may already contain HTML: render it as
     * the explorer would. If rendering fails, show the text escaped.
     */
    private String markdown(String text) {
        if (report != null) {
            try {
                return resolveAnchors(report.md2html(text));
            } catch (Throwable t) {
                // fall through
            }
        }
        return "<p>" + resolveAnchors(esc(text)) + "</p>";
    }

    /**
     * Markdown rendering wraps text in a paragraph: remove it where the text goes inline, as in
     * captions and references.
     */
    private static String inline(String html) {
        String ret = html.trim();
        if (ret.startsWith("<p>") && ret.endsWith("</p>") && ret.indexOf("<p>", 3) < 0) {
            ret = ret.substring(3, ret.length() - 4);
        }
        return ret;
    }

    private static String link(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        int slash = path.lastIndexOf('/');
        return "<a href=\"" + esc(path) + "\">" + esc(slash < 0 ? path : path.substring(slash + 1)) + "</a>";
    }

    /**
     * A number for people: digit grouping for large values, four significant digits for small ones.
     */
    private static String number(Object value) {
        if (!(value instanceof Number)) {
            return esc(str(value));
        }
        double v = ((Number) value).doubleValue();
        if (v == Math.rint(v) && Math.abs(v) < 1e15) {
            return String.format(java.util.Locale.ROOT, "%,d", (long) v).replace(",", "&#8239;");
        }
        if (Math.abs(v) >= 1000) {
            return String.format(java.util.Locale.ROOT, "%,.1f", v).replace(",", "&#8239;");
        }
        return new java.math.BigDecimal(v).round(new java.math.MathContext(4)).stripTrailingZeros().toPlainString();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    /**
     * Join the non-blank values: metadata lists often hold empty strings.
     */
    private static String join(List<String> values) {
        List<String> ret = new ArrayList<>();
        if (values != null) {
            for (String v : values) {
                if (!blank(v)) {
                    ret.add(v.trim());
                }
            }
        }
        return String.join(", ", ret);
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new HashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object o) {
        List<Map<String, Object>> ret = new ArrayList<>();
        if (o instanceof List) {
            for (Object e : (List<Object>) o) {
                if (e instanceof Map) {
                    ret.add((Map<String, Object>) e);
                }
            }
        }
        return ret;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> rawList(Object o) {
        return o instanceof List ? (List<Object>) o : new ArrayList<>();
    }

    static String esc(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder ret = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
            case '<':
                ret.append("&lt;");
                break;
            case '>':
                ret.append("&gt;");
                break;
            case '&':
                ret.append("&amp;");
                break;
            case '"':
                ret.append("&quot;");
                break;
            case '\'':
                ret.append("&#39;");
                break;
            default:
                ret.append(c);
            }
        }
        return ret.toString();
    }

    private static final String CSS = ""
            + ":root{color-scheme:light dark;--fg:#1d1d1f;--muted:#6b6b70;--line:#d9d9de;--bg:#fff;--panel:#f6f6f8;--warn:#fff4e0;--warn-line:#e8b04a}"
            + "@media (prefers-color-scheme:dark){:root{--fg:#e8e8ea;--muted:#9a9aa0;--line:#3a3a40;--bg:#17171a;--panel:#222226;--warn:#3a2e17;--warn-line:#a8792a}}"
            + "body{margin:0;font:15px/1.5 system-ui,-apple-system,'Segoe UI',sans-serif;color:var(--fg);background:var(--bg)}"
            + "header{padding:24px 32px 12px;border-bottom:1px solid var(--line)}h1{margin:0 0 4px;font-size:24px}"
            + ".meta{margin:0;color:var(--muted);font-size:13px;word-break:break-all}"
            + "nav{margin-top:12px}nav a{margin-right:16px;font-size:14px}"
            + "main{padding:8px 32px 48px;max-width:1400px}section{margin-top:28px}h2{font-size:19px;border-bottom:1px solid var(--line);padding-bottom:4px}"
            + "a{color:#2f6fdc}.empty{color:var(--muted);font-style:italic}"
            + ".warnings{background:var(--warn);border:1px solid var(--warn-line);border-radius:6px;padding:4px 16px}.warnings h2{border:0}"
            + ".observation,.node{background:var(--panel);border:1px solid var(--line);border-radius:6px;padding:12px 16px;margin:12px 0}"
            + ".observation h3,.node h3,.node h4{margin:0 0 8px}"
            + "dl{display:grid;grid-template-columns:max-content 1fr;gap:2px 12px;margin:0 0 8px;font-size:14px}dt{color:var(--muted)}dd{margin:0;word-break:break-word}dd p{margin:0}"
            + ".slices{display:flex;flex-wrap:wrap;gap:12px}.slice{margin:0;width:260px;font-size:12px}"
            + ".slice img{width:260px;height:auto;border:1px solid var(--line);background:#fff;image-rendering:pixelated}"
            + ".slice figcaption a{margin-right:6px}"
            + ".legend{list-style:none;padding:0;margin:4px 0}.legend li{display:flex;align-items:center;gap:6px}"
            + ".swatch{display:inline-block;width:12px;height:12px;border:1px solid var(--line)}"
            + ".ramp{height:10px;border:1px solid var(--line);margin:4px 0 0}.ramp-labels{display:flex;justify-content:space-between;margin-bottom:4px}"
            + ".report-figure{margin:12px 0}.report-figure img{max-width:640px;width:100%;border:1px solid var(--line);background:#fff}"
            + ".report-figure figcaption{font-size:14px;margin-top:4px}"
            + ".table-wrap{overflow-x:auto}table{border-collapse:collapse;font-size:13px;margin:8px 0}th,td{border:1px solid var(--line);padding:3px 8px;text-align:left}th{background:var(--panel)}"
            + "pre{background:var(--panel);border:1px solid var(--line);padding:8px;overflow-x:auto;font-size:12px}"
            + ".constant{margin:4px 0;padding:4px 6px;border-left:3px solid #2f6fdc;background:var(--bg)}"
            + ".constant span{color:var(--muted)}.stats{color:var(--muted);margin:2px 0}"
            + ".reference{font-size:14px;margin:6px 0}.reference p{display:inline}.ref-number{color:var(--muted)}"
            + ".hint{color:var(--muted);font-size:13px}"
            + ".tree,.tree ul{list-style:none;margin:0;padding-left:22px}.tree{padding-left:0}"
            + ".tree ul{border-left:1px solid var(--line);margin-left:6px}"
            + ".tree li{margin:4px 0}.tree-node{display:flex;gap:10px;align-items:flex-start}"
            + ".thumb{width:56px;height:56px;object-fit:contain;background:#fff;border:1px solid var(--line);flex:none}"
            + ".node-name{font-weight:600}.node-meta{color:var(--muted);font-size:12px;word-break:break-word}"
            + ".node-computation{font-family:ui-monospace,monospace;font-size:11px;color:var(--muted);word-break:break-all}"
            + ".tree li.ref>.tree-node{opacity:.75}.ref-mark{color:#b26b00;font-weight:600}";
}
