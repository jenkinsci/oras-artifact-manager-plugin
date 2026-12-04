package io.jenkins.plugins.oras_artifacts;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Util;
import hudson.model.BuildListener;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.remoting.VirtualChannel;
import hudson.slaves.WorkspaceList;
import hudson.util.DirScanner;
import hudson.util.io.ArchiverFactory;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Serial;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import jenkins.agents.ControllerToAgentFileCallable;
import jenkins.model.ArtifactManager;
import jenkins.util.VirtualFile;
import org.jenkinsci.plugins.workflow.flow.StashManager;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link ArtifactManager} storing archived artifacts and stashes in an OCI registry through ORAS.
 */
@Restricted(NoExternalUse.class)
public class OrasArtifactManager extends ArtifactManager implements StashManager.StashAwareArtifactManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(OrasArtifactManager.class);

    /**
     * Margin around a build stored by an earlier version in which its files must have been created, to account for
     * clock skew between the controller and agents.
     */
    private static final Duration LEGACY_CREATED_MARGIN = Duration.ofMinutes(5);

    private static final String LEGACY_READ_ONLY =
            "%s was stored by an earlier version of the ORAS Artifact Manager plugin: its artifacts are read-only"
                    + " and its stashes can't be used. Please run a new build.";

    private final OrasGenericArtifactConfig config;

    /**
     * The OCI repository, kept as computed when the build started (e.g. to keep artifacts after a rename).
     * {@code null} when loading a build stored by an earlier version.
     */
    private String repository;

    private String tag;

    /**
     * The job full name, when the build started.
     */
    private String jobFullName;

    /**
     * The build timestamp, {@code null} for builds stored by an earlier version (see {@link #isLegacy()}).
     */
    @CheckForNull
    private Long timestamp;

    private transient Run<?, ?> build;

    public OrasArtifactManager(Run<?, ?> build, OrasGenericArtifactConfig config) {
        this.config = config;
        this.jobFullName = build.getParent().getFullName();
        this.repository = config.repositoryFor(jobFullName);
        this.tag = OrasNaming.buildTag(build.getNumber(), build.getTimeInMillis());
        this.timestamp = build.getTimeInMillis();
        onLoad(build);
    }

    @Override
    public void onLoad(@NonNull Run<?, ?> build) {
        this.build = build;
        if (repository == null) {
            // Stored by an earlier version, using the lossy naming of SECURITY-4062
            this.jobFullName = build.getParent().getFullName();
            this.repository = config.legacyRepositoryFor(jobFullName);
            this.tag = OrasNaming.legacyBuildTag(build.getNumber());
        }
    }

    /**
     * Whether this build was stored by an earlier version. Its artifacts and stashes may have been written by
     * another job, so its artifacts are only visible if its build root belongs to this build, and only those
     * created while this build was running. Nothing is written for such builds.
     */
    boolean isLegacy() {
        return timestamp == null;
    }

    BuildOwner getOwner() {
        return new BuildOwner(jobFullName, build.getNumber(), timestamp);
    }

    /**
     * The time window archived files must have been created in to be visible, if any.
     */
    @CheckForNull
    RegistryClient.CreatedWindow getCreatedWindow() {
        if (!isLegacy()) {
            return null;
        }
        Instant start = Instant.ofEpochMilli(build.getStartTimeInMillis());
        Instant end = build.isBuilding() ? Instant.now() : start.plusMillis(build.getDuration());
        return new RegistryClient.CreatedWindow(start.minus(LEGACY_CREATED_MARGIN), end.plus(LEGACY_CREATED_MARGIN));
    }

    private void checkNotLegacy() throws AbortException {
        if (isLegacy()) {
            throw new AbortException(LEGACY_READ_ONLY.formatted(build));
        }
    }

    @Override
    public void archive(FilePath workspace, Launcher launcher, BuildListener listener, Map<String, String> artifacts)
            throws IOException, InterruptedException {
        if (artifacts.isEmpty()) {
            return;
        }
        checkNotLegacy();
        OrasConnection connection = config.resolve();
        connection.createClient().ensureBuildRoot(repository, tag, getOwner());
        LOGGER.debug("Archiving {} artifact(s) to {}:{}", artifacts.size(), repository, tag);
        workspace.act(new ArchiveFiles(connection, repository, tag, artifacts));
    }

    @Override
    public boolean delete() {
        RegistryClient client = config.createClient();
        if (!isLegacy()) {
            // Stashes stored by earlier versions have no owner, they might belong to another job
            client.deleteAllStashes(repository, tag);
        }
        return client.delete(repository, tag, getOwner());
    }

    @Override
    public VirtualFile root() {
        return new OrasVirtualFile(config.createClient(), repository, tag, getOwner(), getCreatedWindow(), "");
    }

    /**
     * The OCI repository this build's artifacts and referrers are stored under.
     */
    String getRepository() {
        return repository;
    }

    /**
     * The OCI tag of this build's root artifact.
     */
    String getTag() {
        return tag;
    }

    /**
     * The configuration used to reach the registry (registry URL, credentials, etc).
     */
    OrasGenericArtifactConfig getConfig() {
        return config;
    }

    @Override
    public void stash(
            @NonNull String name,
            @NonNull FilePath workspace,
            @NonNull Launcher launcher,
            @NonNull EnvVars env,
            @NonNull TaskListener listener,
            String includes,
            String excludes,
            boolean useDefaultExcludes,
            boolean allowEmpty)
            throws IOException, InterruptedException {
        checkNotLegacy();
        FilePath tempDir = WorkspaceList.tempDir(workspace);
        if (tempDir == null) {
            throw new AbortException("Could not make temporary directory in " + workspace);
        }
        workspace.act(new Stash(
                config.resolve(),
                repository,
                tag,
                getOwner(),
                name,
                includes,
                excludes,
                useDefaultExcludes,
                allowEmpty,
                tempDir.getRemote()));
        listener.getLogger().printf("Stashed '%s'%n", name);
    }

    @Override
    public void unstash(
            @NonNull String name,
            @NonNull FilePath workspace,
            @NonNull Launcher launcher,
            @NonNull EnvVars env,
            @NonNull TaskListener listener)
            throws IOException, InterruptedException {
        checkNotLegacy();
        if (!config.createClient().hasStash(repository, tag, name)) {
            throw new AbortException("No such saved stash '" + name + "'");
        }
        workspace.act(new Unstash(config.resolve(), repository, tag, getOwner(), name));
    }

    @Override
    public void clearAllStashes(@NonNull TaskListener listener) {
        if (isLegacy()) {
            // Stashes stored by earlier versions have no owner, they might belong to another job
            return;
        }
        config.createClient().deleteAllStashes(repository, tag);
        listener.getLogger().println("Deleted all stashes on the ORAS registry");
    }

    @Override
    public void copyAllArtifactsAndStashes(@NonNull Run<?, ?> to, @NonNull TaskListener listener) throws IOException {
        ArtifactManager artifactManager = to.pickArtifactManager();
        if (!(artifactManager instanceof OrasArtifactManager targetManager)) {
            throw new AbortException(
                    "Cannot copy artifacts and stashes to %s using %s".formatted(to, artifactManager.getClass()));
        }
        targetManager.checkNotLegacy();
        RegistryClient client = config.createClient();
        // Copy build artifacts
        List<RegistryClient.ArchivedFile> files =
                client.listArchivedFiles(repository, tag, getOwner(), getCreatedWindow());
        if (!files.isEmpty()) {
            client.ensureBuildRoot(targetManager.repository, targetManager.tag, targetManager.getOwner());
            for (RegistryClient.ArchivedFile file : files) {
                Path tmp = Files.createTempFile("oras-artifact-manager-copy-", ".bin");
                try {
                    try (InputStream is = client.openFile(repository, file)) {
                        Files.copy(is, tmp, StandardCopyOption.REPLACE_EXISTING);
                    }
                    client.archiveFile(targetManager.repository, targetManager.tag, file.path(), tmp);
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
            listener.getLogger().printf("Copied %d artifact(s) to %s%n", files.size(), to);
        }
        // Copy stashes
        if (isLegacy()) {
            listener.getLogger().println(LEGACY_READ_ONLY.formatted(build));
            return;
        }
        int stashes = client.copyAllStashes(
                repository, tag, getOwner(), targetManager.repository, targetManager.tag, targetManager.getOwner());
        if (stashes > 0) {
            listener.getLogger().printf("Copied %d stash(es) to %s%n", stashes, to);
        }
    }

    /**
     * Master to slave callable that uploads archived files to the ORAS registry.
     */
    private record ArchiveFiles(OrasConnection connection, String repository, String tag, Map<String, String> artifacts)
            implements ControllerToAgentFileCallable<Void> {

        @Serial
        private static final long serialVersionUID = 1L;

        @Override
        public Void invoke(File workspace, VirtualChannel channel) {
            RegistryClient client = connection.createClient();
            for (Map.Entry<String, String> entry : artifacts.entrySet()) {
                String archivedPath = entry.getKey();
                Path source = new File(workspace, entry.getValue()).toPath();
                client.archiveFile(repository, tag, archivedPath, source);
            }
            return null;
        }
    }

    /**
     * Master to slave callable that archives and uploads a stash to the ORAS registry.
     */
    private record Stash(
            OrasConnection connection,
            String repository,
            String buildTag,
            BuildOwner owner,
            String name,
            String includes,
            String excludes,
            boolean useDefaultExcludes,
            boolean allowEmpty,
            String tempDir)
            implements ControllerToAgentFileCallable<Void>, Serializable {

        @Serial
        private static final long serialVersionUID = 1L;

        @Override
        public Void invoke(File f, VirtualChannel channel) throws IOException, InterruptedException {
            Path tempDirPath = Paths.get(tempDir);
            Files.createDirectories(tempDirPath);
            Path tmp = Files.createTempFile(tempDirPath, "stash", ".tgz");
            try {
                int count;
                try (OutputStream os = Files.newOutputStream(tmp)) {
                    count = new FilePath(f)
                            .archive(
                                    ArchiverFactory.TARGZ,
                                    os,
                                    new DirScanner.Glob(
                                            Util.fixEmpty(includes) == null ? "**" : includes,
                                            excludes,
                                            useDefaultExcludes));
                }
                if (count == 0 && !allowEmpty) {
                    throw new AbortException("No files included in stash");
                }
                connection.createClient().pushStash(repository, buildTag, owner, name, tmp);
            } finally {
                Files.deleteIfExists(tmp);
            }
            return null;
        }
    }

    /**
     * Master to slave callable that downloads and unpacks a stash from the ORAS registry.
     */
    private record Unstash(OrasConnection connection, String repository, String buildTag, BuildOwner owner, String name)
            implements ControllerToAgentFileCallable<Void> {

        @Serial
        private static final long serialVersionUID = 1L;

        @Override
        public Void invoke(File f, VirtualChannel channel) throws IOException, InterruptedException {
            Path tmp = Files.createTempFile("oras-artifact-manager-unstash-", ".tgz");
            try {
                connection.createClient().pullStash(repository, buildTag, owner, name, tmp);
                try (InputStream is = Files.newInputStream(tmp)) {
                    new FilePath(f).untarFrom(is, FilePath.TarCompression.GZIP);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            return null;
        }
    }
}
