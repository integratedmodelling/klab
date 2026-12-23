package org.integratedmodelling.klab.ide.utils;

import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.FileDialog;
import org.integratedmodelling.klab.api.API;
import org.integratedmodelling.klab.api.API.PUBLIC.Export;
import org.integratedmodelling.klab.api.auth.KlabHttpHeaders;
import org.integratedmodelling.klab.client.utils.JsonUtils;
import org.integratedmodelling.klab.ide.Activator;
import org.integratedmodelling.klab.rest.ObservationReference;

/**
 * Downloads the results archive of a context (k.DL dataflow, datasets for every changed timeslice,
 * k.IM sources, report and project documentation, and a manifest linking them) from the engine and
 * saves it where the user chooses. The archive is built by the engine on the results already
 * computed in the session: nothing is run again.
 */
public class ResultsArchiveExporter {

    private static final String MANIFEST = "manifest.json";

    private ResultsArchiveExporter() {
    }

    /**
     * Ask for a destination and download the archive in a background job. Must be called on the
     * UI thread.
     */
    public static void export(ObservationReference context) {

        if (context == null) {
            Eclipse.INSTANCE.warning("There is no context to export. Run an observation first.");
            return;
        }

        FileDialog fd = new FileDialog(Eclipse.INSTANCE.getShell(), SWT.SAVE);
        fd.setText("Save results archive");
        fd.setFilterExtensions(new String[]{"*.zip"});
        fd.setFileName(defaultFileName(context));
        fd.setOverwrite(true);
        String path = fd.open();
        if (path == null) {
            return;
        }
        File output = new File(path.toLowerCase().endsWith(".zip") ? path : path + ".zip");
        String contextId = context.getId();
        String session = Activator.session().getIdentity();
        String url = Activator.client().getUrl();

        Job job = new Job("Exporting results archive"){
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                try {
                    download(url, session, contextId, output);
                    List<?> warnings = readWarnings(output);
                    Display.getDefault().asyncExec(() -> {
                        String message = "Results archive saved to\n" + output;
                        if (warnings != null && !warnings.isEmpty()) {
                            StringBuilder sb = new StringBuilder(message).append("\n\nWarnings:");
                            for (Object w : warnings) {
                                sb.append("\n- ").append(w);
                            }
                            Eclipse.INSTANCE.warning(sb.toString());
                        } else {
                            Eclipse.INSTANCE.info(message);
                        }
                    });
                    return Status.OK_STATUS;
                } catch (Throwable t) {
                    String error = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                    Display.getDefault().asyncExec(() -> Eclipse.INSTANCE.alert("Results archive export failed: " + error));
                    return Status.OK_STATUS;
                }
            }
        };
        job.setUser(true);
        job.schedule();
    }

    private static void download(String engineUrl, String session, String contextId, File output) throws Exception {

        String endpoint = API.PUBLIC.EXPORT_DATA.replace(API.PUBLIC.P_OBSERVATION, contextId).replace(API.PUBLIC.P_EXPORT,
                Export.ARCHIVE.name().toLowerCase());

        HttpRequest request = HttpRequest.newBuilder(URI.create(engineUrl + endpoint)).GET()
                .header("Accept", "application/zip").header(KlabHttpHeaders.KLAB_AUTHORIZATION, session)
                .header("Authorization", session).build();

        HttpResponse<InputStream> response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()
                .send(request, HttpResponse.BodyHandlers.ofInputStream());

        try (InputStream in = response.body()) {
            if (response.statusCode() != 200) {
                String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                throw new IllegalStateException("engine answered " + response.statusCode()
                        + (body.isBlank() ? "" : (": " + abbreviate(body))));
            }
            File tmp = new File(output.getAbsolutePath() + ".part");
            Files.copy(in, tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static List<?> readWarnings(File archive) {
        File tmp = null;
        try (ZipFile zip = new ZipFile(archive)) {
            ZipEntry entry = zip.getEntry(MANIFEST);
            if (entry == null) {
                return null;
            }
            tmp = File.createTempFile("klab-manifest", ".json");
            try (InputStream in = zip.getInputStream(entry)) {
                Files.copy(in, tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            Map<?, ?> manifest = JsonUtils.load(tmp, Map.class);
            Object warnings = manifest == null ? null : manifest.get("warnings");
            return warnings instanceof List ? (List<?>) warnings : null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (tmp != null) {
                tmp.delete();
            }
        }
    }

    private static String defaultFileName(ObservationReference context) {
        String label = context.getLabel() == null ? "context" : context.getLabel();
        return label.replaceAll("[^A-Za-z0-9._-]+", "_") + "_results_"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".zip";
    }

    private static String abbreviate(String s) {
        s = s.trim();
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }
}
