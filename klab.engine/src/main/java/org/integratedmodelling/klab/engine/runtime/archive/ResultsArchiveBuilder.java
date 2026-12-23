package org.integratedmodelling.klab.engine.runtime.archive;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;

import org.integratedmodelling.kim.api.IContextualizable;
import org.integratedmodelling.kim.api.IKimNamespace;
import org.integratedmodelling.kim.api.IKimProject;
import org.integratedmodelling.klab.Observations;
import org.integratedmodelling.klab.Version;
import org.integratedmodelling.klab.api.data.ILocator;
import org.integratedmodelling.klab.api.data.adapters.IResourceImporter;
import org.integratedmodelling.klab.api.documentation.IReport;
import org.integratedmodelling.klab.api.documentation.IReport.View;
import org.integratedmodelling.klab.api.model.INamespace;
import org.integratedmodelling.klab.api.observations.IObservation;
import org.integratedmodelling.klab.api.observations.IObservationGroup;
import org.integratedmodelling.klab.api.observations.IState;
import org.integratedmodelling.klab.api.provenance.IArtifact;
import org.integratedmodelling.klab.api.runtime.ISession;
import org.integratedmodelling.klab.api.runtime.dataflow.IActuator;
import org.integratedmodelling.klab.api.runtime.monitoring.IMonitor;
import org.integratedmodelling.klab.components.geospace.visualization.Renderer;
import org.integratedmodelling.klab.components.localstorage.impl.TimesliceLocator;
import org.integratedmodelling.klab.components.runtime.observations.State;
import org.integratedmodelling.klab.dataflow.Actuator;
import org.integratedmodelling.klab.dataflow.Dataflow;
import org.integratedmodelling.klab.documentation.Report;
import org.integratedmodelling.klab.engine.runtime.api.IRuntimeScope;
import org.integratedmodelling.klab.exceptions.KlabIOException;
import org.integratedmodelling.klab.rest.DocumentationNode;
import org.integratedmodelling.klab.rest.StateSummary;
import org.integratedmodelling.klab.utils.FileUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.integratedmodelling.klab.utils.ZipUtils;

/**
 * Packs the results of the runs made in a context into a single zip archive:
 *
 * <pre>
 * dataflow.kdl                          the dataflow that produced the results
 * data/&lt;actuator&gt;__init.tiff            each state at initialization
 * data/&lt;actuator&gt;__&lt;yyyy-MM-ddTHHmmssZ&gt;.tiff  each later timeslice where the state changed (UTC start)
 * data/&lt;actuator&gt;.json                  observation groups, as GeoJSON
 * kim/&lt;project&gt;/&lt;path&gt;.kim              source of every namespace whose models were used
 * documentation/report/&lt;view&gt;.json      the context's report, one file per view, as the explorer gets it
 * documentation/projects/&lt;project&gt;/...   the documentation files of the namespaces in kim/
 * preview/&lt;same name as the tiff&gt;.png    a rendered preview of each GeoTIFF, as shown in the explorer
 * preview/&lt;actuator&gt;.svg               a simplified map of each GeoJSON
 * manifest.json                         explicit links between all of the above
 * index.html                            a readable overview of all of the above, for people
 * </pre>
 *
 * The HTML page is only a convenience: tools should read manifest.json and the JSON report views.
 *
 * File names start with the name of the actuator that computed the observation, which is the name
 * the k.DL code uses for it. Raster sidecar files written by the exporter (QGIS style, raster
 * attribute tables) sit next to their GeoTIFF.
 */
public class ResultsArchiveBuilder {

    public static final String DATAFLOW_FILE = "dataflow.kdl";
    public static final String MANIFEST_FILE = "manifest.json";
    public static final String DATA_DIR = "data";
    public static final String KIM_DIR = "kim";
    public static final String DOCUMENTATION_DIR = "documentation";
    public static final String PREVIEW_DIR = "preview";
    public static final String INDEX_FILE = "index.html";

    /** Maximum size in pixels of the PNG previews, as the explorer asks for its maps. */
    private static final int[] PREVIEW_VIEWPORT = {800, 800};

    /**
     * The report views that are exported. PROVENANCE and REFERENCES are left out: the first is
     * always empty and the second is not implemented (references are part of the REPORT view).
     */
    private static final View[] REPORT_VIEWS = {View.REPORT, View.FIGURES, View.TABLES, View.RESOURCES,
            View.MODELS};

    private static final DateTimeFormatter FILE_TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private final IObservation context;
    private final IRuntimeScope scope;
    private final ISession session;
    private final IMonitor monitor;

    private final Map<String, Actuator> actuatorsByName = new HashMap<>();
    private final Map<String, Actuator> actuatorsByDefinition = new HashMap<>();
    private final Map<String, INamespace> namespaces = new LinkedHashMap<>();
    private final Map<String, String> kimPaths = new HashMap<>();
    private final Map<String, File> projectRoots = new LinkedHashMap<>();
    private final Map<View, List<DocumentationNode>> reportViews = new HashMap<>();
    private final Map<String, Set<String>> documentedIds = new LinkedHashMap<>();

    /** @documented(id), @documented("id"), @documented(value = id) or @documented(id = id) */
    private static final Pattern DOCUMENTED = Pattern
            .compile("@documented\\s*\\(\\s*(?:(?:value|id)\\s*=\\s*)?[\"']?([A-Za-z0-9_.\\-]+)");
    private final Set<String> usedBaseNames = new HashSet<>();
    private final List<String> warnings = new ArrayList<>();

    public ResultsArchiveBuilder(IObservation context) {
        this.context = context;
        this.scope = (IRuntimeScope) context.getScope();
        this.session = scope.getSession();
        this.monitor = session == null ? scope.getMonitor() : session.getMonitor();
    }

    /**
     * Build the archive into a new temporary zip file. The caller owns the file and should delete it
     * after use.
     */
    public File build() {

        File staging = null;
        try {
            staging = Files.createTempDirectory("klab-results").toFile();
            File dataDir = new File(staging, DATA_DIR);
            dataDir.mkdirs();

            Dataflow dataflow = scope.getDataflow() instanceof Dataflow ? (Dataflow) scope.getDataflow() : null;
            String kdl = dataflow == null ? "" : dataflow.getKdlCode();
            writeString(new File(staging, DATAFLOW_FILE), kdl);
            if (dataflow != null) {
                collectActuators(dataflow);
            } else {
                warnings.add("no dataflow is available for context " + context.getId());
            }

            List<Map<String, Object>> kim = writeKim(new File(staging, KIM_DIR));
            Map<String, Object> documentation = writeDocumentation(staging);

            List<Map<String, Object>> observations = new ArrayList<>();
            for (IArtifact child : scope.getChildArtifactsOf(context)) {
                if (child instanceof IObservation) {
                    observations.add(exportObservation((IObservation) child, dataDir));
                }
            }

            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("klabVersion", Version.CURRENT);
            manifest.put("created", Instant.now().toString());
            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("id", context.getId());
            ctx.put("name", context.getObservable().getName());
            ctx.put("observable", context.getObservable().getDefinition());
            manifest.put("context", ctx);
            manifest.put("dataflow", DATAFLOW_FILE);
            manifest.put("observations", observations);
            manifest.put("dataflowTree", dataflow == null ? new ArrayList<>() : dataflowTree(dataflow, observations));
            manifest.put("kim", kim);
            manifest.put("documentation", documentation);
            manifest.put("html", INDEX_FILE);
            manifest.put("warnings", warnings);
            try {
                IReport report = scope.getReport();
                writeString(new File(staging, INDEX_FILE), new ResultsArchiveHtml(manifest, reportViews,
                        report instanceof Report ? (Report) report : null).render());
            } catch (Throwable t) {
                manifest.remove("html");
                warnings.add("the HTML overview could not be written: "
                        + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
            }
            // not JsonUtils.printAsJson: it unwraps single-element arrays, which breaks the schema
            writeString(new File(staging, MANIFEST_FILE),
                    new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(manifest));

            File zip = File.createTempFile("klab-results", ".zip");
            // zip4j refuses to write over an existing file
            FileUtils.deleteQuietly(zip);
            ZipUtils.zip(zip, staging, false, true);
            return zip;

        } catch (IOException e) {
            throw new KlabIOException(e);
        } finally {
            if (staging != null) {
                FileUtils.deleteQuietly(staging);
            }
        }
    }

    /*
     * ------------------------------------------------------------------ dataflow
     */

    private void collectActuators(IActuator actuator) {
        if (actuator instanceof Actuator && !(actuator instanceof Dataflow)) {
            Actuator a = (Actuator) actuator;
            if (a.getName() != null && !a.isReference() && !a.isInput()) {
                register(a.getName(), a);
                if (a.getAlias() != null) {
                    register(a.getAlias(), a);
                }
            }
            if (a.getName() != null && !a.isReference() && !a.isInput() && a.getObservable() != null) {
                Actuator existing = actuatorsByDefinition.get(a.getObservable().getDefinition());
                if (existing == null || (existing.getModel() == null && a.getModel() != null)) {
                    actuatorsByDefinition.put(a.getObservable().getDefinition(), a);
                }
            }
            if (a.getModel() != null && a.getModel().getNamespace() != null) {
                namespaces.putIfAbsent(a.getModel().getNamespace().getId(), a.getModel().getNamespace());
            }
        }
        /*
         * getChildren(), not getActuators(): the latter hides child dataflows, which is where the
         * actuators of each observation made in the context live.
         */
        for (IActuator child : actuator.getChildren()) {
            collectActuators(child);
        }
    }

    /**
     * The actuators of the dataflow as a tree of dependencies: each node is computed from its
     * children. A child that was already computed elsewhere in the dataflow is a reference: it has
     * no children of its own and points to the observation computed by the original.
     */
    private List<Map<String, Object>> dataflowTree(Dataflow dataflow, List<Map<String, Object>> observations) {
        Map<String, Object> observationIds = new HashMap<>();
        for (Map<String, Object> o : observations) {
            if (o.get("actuator") != null) {
                observationIds.put(o.get("actuator").toString(), o.get("id"));
            }
        }
        List<Map<String, Object>> ret = new ArrayList<>();
        for (IActuator child : dataflow.getChildren()) {
            treeNodes(child, observationIds, ret);
        }
        return ret;
    }

    private void treeNodes(IActuator actuator, Map<String, Object> observationIds, List<Map<String, Object>> out) {

        if (!(actuator instanceof Actuator) || actuator instanceof Dataflow || actuator.getName() == null) {
            // child dataflows and anonymous actuators are not shown: their children take their place
            for (IActuator child : actuator.getChildren()) {
                treeNodes(child, observationIds, out);
            }
            return;
        }

        Actuator a = (Actuator) actuator;
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("name", a.getName());
        node.put("alias", a.getAlias());
        node.put("observable", a.getObservable() == null ? null : a.getObservable().getDefinition());
        node.put("model", a.getModel() == null ? null : a.getModel().getName());
        node.put("observation", observationIds.get(a.getName()));
        boolean reference = a.isReference() || a.isInput();
        node.put("reference", reference);

        List<String> computations = new ArrayList<>();
        for (IContextualizable c : a.getComputation()) {
            if (c.getUrn() != null) {
                computations.add("resource " + c.getUrn());
            } else if (c.getServiceCall() != null) {
                computations.add(c.getServiceCall().getName());
            } else if (c.getType() != null) {
                computations.add(c.getType().name().toLowerCase());
            }
        }
        node.put("computations", computations);

        List<Map<String, Object>> children = new ArrayList<>();
        if (!reference) {
            for (IActuator child : a.getChildren()) {
                treeNodes(child, observationIds, children);
            }
        }
        node.put("children", children);
        out.add(node);
    }

    private void register(String name, Actuator actuator) {
        Actuator existing = actuatorsByName.get(name);
        // prefer the actuator that carries the model that computed the observation
        if (existing == null || (existing.getModel() == null && actuator.getModel() != null)) {
            actuatorsByName.put(name, actuator);
        }
    }

    private Actuator findActuator(IObservation observation) {
        Actuator ret = actuatorsByName.get(observation.getObservable().getReferenceName());
        if (ret == null) {
            ret = actuatorsByName.get(observation.getObservable().getName());
        }
        if (ret == null) {
            ret = actuatorsByDefinition.get(observation.getObservable().getDefinition());
        }
        return ret;
    }

    /*
     * ------------------------------------------------------------------ k.IM
     */

    private List<Map<String, Object>> writeKim(File kimDir) throws IOException {

        List<Map<String, Object>> ret = new ArrayList<>();
        Map<String, KimSourceSnapshots.Snapshot> snapshots = KimSourceSnapshots.get(session);

        for (INamespace namespace : namespaces.values()) {

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("namespace", namespace.getId());
            ret.add(entry);

            KimSourceSnapshots.Snapshot snapshot = snapshots.get(namespace.getId());
            IKimNamespace statement = KimSourceSnapshots.getStatement(namespace);
            File file = snapshot != null ? snapshot.file : (statement == null ? null : statement.getFile());
            String project = snapshot != null ? snapshot.project
                    : (statement == null || statement.getProject() == null ? null : statement.getProject().getName());
            File root = snapshot != null ? snapshot.projectRoot
                    : (statement == null || statement.getProject() == null ? null : statement.getProject().getRoot());

            entry.put("project", project);
            if (project != null && root != null) {
                projectRoots.putIfAbsent(project, root);
            }

            String source = null;
            if (snapshot != null) {
                source = snapshot.source;
                entry.put("source", "snapshot");
                boolean changed = file != null && file.exists() && file.lastModified() != snapshot.fileLastModified;
                entry.put("modifiedAfterRun", changed);
                if (changed) {
                    warnings.add("namespace " + namespace.getId()
                            + " was modified after the run: the archive contains the version used by the run");
                }
            } else if (file != null && file.isFile()) {
                source = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                entry.put("source", "disk");
                warnings.add("no copy of namespace " + namespace.getId()
                        + " was taken at run time: the archive contains the current file, which may differ from the one used");
            } else {
                entry.put("source", "missing");
                warnings.add("namespace " + namespace.getId() + " has no local k.IM file (component or remote namespace)");
            }

            if (source != null) {
                String path = KIM_DIR + "/" + safe(project == null ? "_" : project) + "/" + relativeKimPath(file, root,
                        namespace.getId());
                File out = new File(kimDir.getParentFile(), path);
                out.getParentFile().mkdirs();
                writeString(out, source);
                if (project != null) {
                    collectDocumentedIds(project, source);
                }
                entry.put("path", path);
                kimPaths.put(namespace.getId(), path);
            }
        }

        return ret;
    }

    private String relativeKimPath(File file, File root, String namespaceId) {
        if (file != null && root != null) {
            try {
                String rel = root.getCanonicalFile().toPath().relativize(file.getCanonicalFile().toPath()).toString()
                        .replace(File.separatorChar, '/');
                if (!rel.startsWith("..")) {
                    return rel;
                }
            } catch (Exception e) {
                // fall through
            }
        }
        return file != null ? file.getName() : (namespaceId + ".kim");
    }

    /*
     * ------------------------------------------------------------------ documentation
     */

    /**
     * Write the report views as raw JSON (the same documentation nodes the explorer receives) and
     * copy the project documentation used by the namespaces in the archive. Must run after
     * {@link #writeKim(File)}, which collects the projects.
     */
    private Map<String, Object> writeDocumentation(File staging) throws IOException {

        Map<String, Object> ret = new LinkedHashMap<>();

        List<Map<String, Object>> views = new ArrayList<>();
        ret.put("report", views);
        IReport report = scope.getReport();
        if (report instanceof Report) {
            File reportDir = new File(staging, DOCUMENTATION_DIR + "/report");
            reportDir.mkdirs();
            ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
                    .enable(SerializationFeature.WRITE_NULL_MAP_VALUES).disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);
            for (View view : REPORT_VIEWS) {
                String name = view.name().toLowerCase();
                try {
                    List<DocumentationNode> nodes = ((Report) report).getView(view, null);
                    if (nodes == null || nodes.isEmpty()) {
                        continue;
                    }
                    reportViews.put(view, nodes);
                    String path = DOCUMENTATION_DIR + "/report/" + name + ".json";
                    writeString(new File(staging, path), mapper.writeValueAsString(nodes));
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("view", name);
                    entry.put("path", path);
                    entry.put("nodes", nodes.size());
                    views.add(entry);
                } catch (Throwable t) {
                    warnings.add("report view " + name + " could not be exported: "
                            + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
                }
            }
        } else {
            warnings.add("no report is available for context " + context.getId());
        }

        List<Map<String, Object>> projects = new ArrayList<>();
        ret.put("projects", projects);
        for (Map.Entry<String, File> project : projectRoots.entrySet()) {
            Set<String> docIds = documentedIds.get(project.getKey());
            File docs = new File(project.getValue(), IKimProject.DOCUMENTATION_FOLDER);
            if (docIds == null || docIds.isEmpty() || !docs.isDirectory()) {
                continue;
            }
            /*
             * Only the catalogs that the @documented annotations of the archived namespaces point
             * to, plus the project's references, which any of them may cite.
             */
            Set<String> relativePaths = new java.util.TreeSet<>();
            for (String docId : docIds) {
                relativePaths.add(documentationPath(docId));
            }
            relativePaths.add("references.json");

            String path = DOCUMENTATION_DIR + "/projects/" + safe(project.getKey());
            List<String> files = new ArrayList<>();
            for (String relative : relativePaths) {
                File source = new File(docs, relative);
                if (source.isFile()) {
                    FileUtils.copyFile(source, new File(staging, path + "/" + relative));
                    files.add(path + "/" + relative);
                }
            }
            if (files.isEmpty()) {
                continue;
            }
            List<String> ids = new ArrayList<>(docIds);
            ids.sort(null);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("project", project.getKey());
            entry.put("path", path);
            entry.put("documentedIds", ids);
            entry.put("files", files);
            projects.add(entry);
        }

        return ret;
    }

    /**
     * The documentation ids in the @documented annotations of a k.IM source, wherever they are
     * (namespace, models, tables): the engine only looks at those of models, but all of them
     * document the namespace.
     */
    private void collectDocumentedIds(String project, String source) {
        Matcher m = DOCUMENTED.matcher(source);
        while (m.find()) {
            documentedIds.computeIfAbsent(project, p -> new java.util.TreeSet<>()).add(m.group(1));
        }
    }

    /**
     * The path of the catalog for a documentation id within the project's documentation folder,
     * as in IDocumentation.getDocumentationFile(), which cannot be used here because it creates
     * the folders it walks.
     */
    private static String documentationPath(String docId) {
        String[] path = docId.split("\\.");
        StringBuilder ret = new StringBuilder();
        for (int i = 0; i < path.length - 1; i++) {
            ret.append(path[i]).append('/');
        }
        return ret.append("documentation.json").toString();
    }

    /*
     * ------------------------------------------------------------------ data
     */

    private Map<String, Object> exportObservation(IObservation observation, File dataDir) {

        Actuator actuator = findActuator(observation);
        String name = actuator != null ? actuator.getName() : observation.getObservable().getReferenceName();

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", observation.getId());
        entry.put("actuator", actuator == null ? null : actuator.getName());
        entry.put("name", name);
        entry.put("observable", observation.getObservable().getDefinition());
        if (actuator != null && actuator.getModel() != null) {
            entry.put("model", actuator.getModel().getName());
            INamespace ns = actuator.getModel().getNamespace();
            if (ns != null) {
                entry.put("kim", kimPaths.get(ns.getId()));
            }
        }
        if (actuator == null) {
            warnings.add("observation " + name + " could not be matched to an actuator in the dataflow");
        }

        List<Map<String, Object>> files = new ArrayList<>();
        entry.put("files", files);

        try {
            if (observation instanceof IState) {
                exportState((IState) observation, uniqueBaseName(name), dataDir, files);
            } else if (observation instanceof IObservationGroup) {
                exportGroup(observation, uniqueBaseName(name), dataDir, files);
            } else {
                entry.put("skipped", "observations of this type are not exported");
            }
            if (files.isEmpty() && !entry.containsKey("skipped")) {
                entry.put("skipped", "no export format available for this observation");
            }
        } catch (Throwable t) {
            entry.put("error", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            warnings.add("export of " + name + " failed: " + entry.get("error"));
        }

        return entry;
    }

    private void exportState(IState state, String baseName, File dataDir, List<Map<String, Object>> files) {

        if (Observations.INSTANCE.getExportFormats(state).stream().noneMatch(f -> "tiff".equals(f.getValue()))) {
            return;
        }

        List<ILocator> slices = state instanceof State ? ((State) state).getSliceLocators() : new ArrayList<>();
        if (slices.isEmpty()) {
            // no timeslice storage: a single, non-temporal or initialization-only state
            exportRaster(state, state.getScale().initialization(), baseName + "__init", true, null, null, dataDir,
                    files);
            return;
        }

        for (ILocator locator : slices) {
            TimesliceLocator slice = (TimesliceLocator) locator;
            boolean init = slice.getTimestamp() < 0;
            Long start = slice.getStart() == null ? null : slice.getStart().getMilliseconds();
            Long end = slice.getEnd() == null ? null : slice.getEnd().getMilliseconds();
            String fileName = init || start == null
                    ? baseName + "__init"
                    : baseName + "__" + FILE_TIMESTAMP.format(Instant.ofEpochMilli(start));
            exportRaster(state, slice, fileName, init, start, end, dataDir, files);
        }
    }

    private void exportRaster(IState state, ILocator locator, String fileName, boolean init, Long start, Long end,
            File dataDir, List<Map<String, Object>> files) {

        fileName = uniqueFileName(fileName);

        ensureColormap(state, locator);

        /*
         * Asking for a .zip with "no folders" and "no zip" makes the raster exporter write the
         * GeoTIFF and its style/attribute sidecars flat into dataDir as fileName.*
         */
        Observations.INSTANCE.export(state, locator, new File(dataDir, fileName + ".zip"), "tiff", null, monitor,
                IResourceImporter.OPTION_DO_NOT_CREATE_INDIVIDUAL_FOLDERS, true,
                IResourceImporter.OPTION_DO_NOT_ZIP_MULTIPLE_FILES, true);

        File tiff = new File(dataDir, fileName + ".tiff");
        if (!tiff.exists()) {
            warnings.add("no GeoTIFF was produced for " + fileName);
            return;
        }

        Map<String, Object> f = new LinkedHashMap<>();
        f.put("path", DATA_DIR + "/" + tiff.getName());
        f.put("initialization", init);
        if (!init && start != null) {
            f.put("start", start);
            f.put("startTime", Instant.ofEpochMilli(start).toString());
        }
        if (!init && end != null) {
            f.put("end", end);
            f.put("endTime", Instant.ofEpochMilli(end).toString());
        }
        List<String> sidecars = new ArrayList<>();
        String _fileName = fileName;
        File[] siblings = dataDir.listFiles((dir, n) -> n.startsWith(_fileName + ".") && !n.equals(tiff.getName()));
        if (siblings != null) {
            for (File s : siblings) {
                sidecars.add(DATA_DIR + "/" + s.getName());
            }
        }
        f.put("sidecars", sidecars);
        writePreview(state, locator, fileName, dataDir.getParentFile(), f);
        files.add(f);
    }

    /**
     * Render the slice to a PNG as the explorer does, and record the legend of the colors used. Both
     * are only there for people to look at the results: a failure is a warning, never an error.
     */
    private void writePreview(IState state, ILocator locator, String fileName, File staging, Map<String, Object> f) {

        Map<String, Object> statistics = null;
        try {
            StateSummary summary = Observations.INSTANCE.getStateSummary(state, locator);
            if (summary != null && summary.getColormap() != null) {
                Map<String, Object> legend = new LinkedHashMap<>();
                legend.put("type", summary.getColormap().getType() == null ? null : summary.getColormap().getType().name());
                legend.put("colors", summary.getColormap().getColors());
                legend.put("labels", summary.getColormap().getLabels());
                legend.put("range", summary.getRange());
                f.put("legend", legend);
            }
            if (summary != null && state.getDataKey() == null && state.getType() == IArtifact.Type.NUMBER) {
                statistics = statistics(state, summary);
                f.put("statistics", statistics);
            }
        } catch (Throwable t) {
            // the legend and statistics are optional
        }

        try {
            /*
             * false: a single-valued state would otherwise be drawn as its value in white text,
             * which cannot be seen on a white page. Paint it in one color instead.
             */
            BufferedImage image = Renderer.INSTANCE.render(state, locator, PREVIEW_VIEWPORT, false);
            if (statistics != null && Boolean.TRUE.equals(statistics.get("singleValued"))) {
                statistics.put("previewColor",
                        String.format("#%06x", Renderer.SINGLE_VALUE_COLOR.getRGB() & 0xFFFFFF));
            }
            File previewDir = new File(staging, PREVIEW_DIR);
            previewDir.mkdirs();
            String path = PREVIEW_DIR + "/" + fileName + ".png";
            ImageIO.write(image, "png", new File(staging, path));
            f.put("preview", path);
        } catch (Throwable t) {
            warnings.add("no preview could be rendered for " + fileName + ": "
                    + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
        }
    }


    /**
     * Statistics of a numeric slice. A single-valued slice renders as a blank image, because there
     * is no range to color: its value is what people need to see.
     */
    private Map<String, Object> statistics(IState state, StateSummary summary) {
        Map<String, Object> ret = new LinkedHashMap<>();
        List<Double> range = summary.getRange();
        if (range != null && range.size() == 2) {
            putFinite(ret, "min", range.get(0));
            putFinite(ret, "max", range.get(1));
        }
        putFinite(ret, "mean", summary.getMean());
        putFinite(ret, "nodataPercentage", summary.getNodataPercentage());
        ret.put("singleValued", summary.isSingleValued() && !summary.isDegenerate());
        if (state.getObservable().getUnit() != null) {
            ret.put("unit", state.getObservable().getUnit().toString());
        } else if (state.getObservable().getCurrency() != null) {
            ret.put("unit", state.getObservable().getCurrency().toString());
        }
        return ret;
    }

    /** NaN and infinities are not valid JSON: leave them out. */
    private static void putFinite(Map<String, Object> map, String key, Double value) {
        if (value != null && Double.isFinite(value)) {
            map.put(key, value);
        }
    }

    /**
     * The QGIS style written next to each GeoTIFF takes its colors from the colormap in the state
     * summary, which only exists once the state has been rendered (e.g. shown in the explorer).
     * Without it the style falls back to a white-to-black ramp, so render here as the explorer does.
     */
    private void ensureColormap(IState state, ILocator locator) {
        try {
            StateSummary summary = Observations.INSTANCE.getStateSummary(state, locator);
            if (summary != null && summary.getColormap() == null) {
                Renderer.INSTANCE.getRasterSymbolizer(state, locator);
            }
        } catch (Throwable t) {
            // keep going: the export will just use the default greyscale style
        }
    }

    private void exportGroup(IObservation group, String baseName, File dataDir, List<Map<String, Object>> files) {

        if (Observations.INSTANCE.getExportFormats(group).stream().noneMatch(f -> "json".equals(f.getValue()))) {
            return;
        }

        File out = Observations.INSTANCE.export(group, group.getScale(), new File(dataDir, baseName + ".json"), "json",
                null, monitor);
        if (out != null && out.exists()) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("path", DATA_DIR + "/" + out.getName());
            writeVectorPreview(group, out, baseName, dataDir.getParentFile(), f);
            files.add(f);
        }
    }

    /**
     * Draw the GeoJSON as an SVG map (see {@link ResultsArchiveSvg}, which also keeps it small). Only
     * there for people to look at the results: a failure is a warning, never an error.
     */
    private void writeVectorPreview(IObservation group, File geojson, String baseName, File staging,
            Map<String, Object> f) {

        String fileName = uniqueFileName(baseName);
        try {
            boolean geographic = group.getScale().getSpace() != null
                    && group.getScale().getSpace().getProjection() != null
                    && !group.getScale().getSpace().getProjection().isMeters();
            new File(staging, PREVIEW_DIR).mkdirs();
            String path = PREVIEW_DIR + "/" + fileName + ".svg";
            ResultsArchiveSvg.Result result = ResultsArchiveSvg.write(geojson, new File(staging, path), geographic);
            if (result.message != null) {
                warnings.add("no preview could be drawn for " + fileName + ": " + result.message);
                return;
            }
            f.put("preview", path);
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("features", result.features);
            info.put("drawn", result.drawn);
            info.put("points", result.points);
            info.put("gridPixels", result.grid);
            info.put("truncated", result.truncated);
            f.put("previewInfo", info);
            if (result.truncated) {
                warnings.add("the preview of " + fileName + " is incomplete: it shows " + result.drawn + " of "
                        + result.features + " features (the GeoJSON in " + DATA_DIR + "/ has all of them)");
            }
        } catch (Throwable t) {
            warnings.add("no preview could be drawn for " + fileName + ": "
                    + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
        }
    }

    /*
     * ------------------------------------------------------------------ names
     */

    private String uniqueBaseName(String name) {
        String base = safe(name);
        String ret = base;
        int i = 2;
        while (!usedBaseNames.add(ret)) {
            ret = base + "_" + (i++);
        }
        return ret;
    }

    private final Set<String> usedFileNames = new HashSet<>();

    private String uniqueFileName(String name) {
        String ret = name;
        int i = 2;
        while (!usedFileNames.add(ret)) {
            ret = name + "_" + (i++);
        }
        return ret;
    }

    /**
     * Make a name safe for all common file systems, keeping it recognizable.
     */
    static String safe(String name) {
        if (name == null || name.isEmpty()) {
            return "_";
        }
        return name.replaceAll("[^A-Za-z0-9._-]+", "_");
    }

    private static void writeString(File file, String content) throws IOException {
        Files.write(file.toPath(), (content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
    }
}
