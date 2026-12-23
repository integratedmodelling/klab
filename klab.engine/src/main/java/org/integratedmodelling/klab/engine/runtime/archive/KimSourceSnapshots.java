package org.integratedmodelling.klab.engine.runtime.archive;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;

import org.integratedmodelling.kim.api.IKimNamespace;
import org.integratedmodelling.klab.api.model.INamespace;
import org.integratedmodelling.klab.api.runtime.ISession;
import org.integratedmodelling.klab.api.runtime.dataflow.IActuator;
import org.integratedmodelling.klab.dataflow.Actuator;
import org.integratedmodelling.klab.dataflow.Dataflow;
import org.integratedmodelling.klab.model.Namespace;

/**
 * Keeps, per session, a copy of the k.IM source of every namespace whose models took part in a
 * dataflow run, taken at the moment the run started. The {@link ResultsArchiveBuilder} uses these
 * copies so that the archived k.IM matches the results even if the files were edited after the run.
 * <p>
 * A later run that uses the same namespace replaces the copy, so the archive always reflects the
 * source used by the most recent run of each namespace in the session. Sessions are weakly
 * referenced, so copies disappear with their session.
 */
public class KimSourceSnapshots {

    /**
     * One copy of a namespace's source.
     */
    public static class Snapshot {

        public final String namespace;
        public final String project;
        public final File file;
        public final File projectRoot;
        public final String source;
        public final long fileLastModified;
        public final long takenAt;

        Snapshot(String namespace, String project, File file, File projectRoot, String source, long fileLastModified) {
            this.namespace = namespace;
            this.project = project;
            this.file = file;
            this.projectRoot = projectRoot;
            this.source = source;
            this.fileLastModified = fileLastModified;
            this.takenAt = System.currentTimeMillis();
        }
    }

    private static final Map<ISession, Map<String, Snapshot>> snapshots = Collections
            .synchronizedMap(new WeakHashMap<>());

    private KimSourceSnapshots() {
    }

    /**
     * Copy the source of all namespaces used by the models in the passed dataflow. Files whose
     * modification time has not changed since the last copy are not read again. Never throws: a
     * failure here must not stop the run.
     */
    public static void record(Dataflow dataflow, ISession session) {
        if (dataflow == null || session == null) {
            return;
        }
        try {
            Map<String, Snapshot> sessionSnapshots = snapshots.computeIfAbsent(session,
                    s -> Collections.synchronizedMap(new HashMap<>()));
            recordActuator(dataflow, sessionSnapshots);
        } catch (Throwable t) {
            // ignore: archiving support must never interfere with contextualization
        }
    }

    /**
     * Return the copies taken in the passed session, by namespace id. Never null.
     */
    public static Map<String, Snapshot> get(ISession session) {
        Map<String, Snapshot> ret = session == null ? null : snapshots.get(session);
        if (ret == null) {
            return Collections.emptyMap();
        }
        synchronized (ret) {
            return new HashMap<>(ret);
        }
    }

    private static void recordActuator(IActuator actuator, Map<String, Snapshot> sessionSnapshots) {
        if (actuator instanceof Actuator && ((Actuator) actuator).getModel() != null) {
            recordNamespace(((Actuator) actuator).getModel().getNamespace(), sessionSnapshots);
        }
        // getChildren(), not getActuators(), which hides child dataflows
        for (IActuator child : actuator.getChildren()) {
            recordActuator(child, sessionSnapshots);
        }
    }

    private static void recordNamespace(INamespace namespace, Map<String, Snapshot> sessionSnapshots) {

        IKimNamespace statement = getStatement(namespace);
        if (statement == null || statement.getFile() == null) {
            return;
        }

        File file = statement.getFile();
        if (!file.isFile() || !file.canRead()) {
            return;
        }

        Snapshot previous = sessionSnapshots.get(namespace.getId());
        if (previous != null && previous.file.equals(file) && previous.fileLastModified == file.lastModified()) {
            return;
        }

        try {
            String source = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            String project = statement.getProject() == null ? null : statement.getProject().getName();
            File root = statement.getProject() == null ? null : statement.getProject().getRoot();
            sessionSnapshots.put(namespace.getId(),
                    new Snapshot(namespace.getId(), project, file, root, source, file.lastModified()));
        } catch (Throwable t) {
            // unreadable: the archive will report the namespace without source
        }
    }

    static IKimNamespace getStatement(INamespace namespace) {
        if (namespace instanceof Namespace) {
            return ((Namespace) namespace).getStatement();
        }
        return null;
    }
}
