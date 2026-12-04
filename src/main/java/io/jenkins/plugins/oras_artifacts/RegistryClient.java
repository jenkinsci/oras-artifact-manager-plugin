package io.jenkins.plugins.oras_artifacts;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.AbortException;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serial;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;
import land.oras.Annotations;
import land.oras.ArtifactType;
import land.oras.Config;
import land.oras.ContainerRef;
import land.oras.Layer;
import land.oras.LocalPath;
import land.oras.Manifest;
import land.oras.ManifestDescriptor;
import land.oras.OCI;
import land.oras.Referrers;
import land.oras.Registry;
import land.oras.exception.OrasException;
import land.oras.utils.Const;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wraps a {@link Registry}
 */
@Restricted(NoExternalUse.class)
public final class RegistryClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(RegistryClient.class);

    private final Registry registry;

    RegistryClient(@NonNull Registry registry) {
        this.registry = registry;
    }

    /**
     * A file archived as a referrer of a build root artifact.
     * @param path the archived path, relative to the artifacts root
     * @param manifestDigest the digest of the file's own (referrer) manifest
     * @param layer the single content layer of the file
     */
    public record ArchivedFile(String path, String manifestDigest, Layer layer) {}

    /**
     * Time window in which the referrers of a build root must have been created to be listed.
     * @param from the earliest creation time
     * @param to the latest creation time
     */
    record CreatedWindow(Instant from, Instant to) implements Serializable {

        @Serial
        private static final long serialVersionUID = 1L;

        boolean contains(@CheckForNull Instant created) {
            return created != null && !created.isBefore(from) && !created.isAfter(to);
        }
    }

    private ContainerRef ref(String repository, String tag) {
        return ContainerRef.parse("%s:%s".formatted(repository, tag)).forRegistry(registry);
    }

    private ContainerRef repositoryRef(String repository) {
        return ContainerRef.parse(repository).forRegistry(registry);
    }

    /**
     * Return whether a manifest exists for the given repository/tag.
     */
    public boolean exists(String repository, String tag) {
        try {
            registry.getDescriptor(ref(repository, tag));
            return true;
        } catch (OrasException e) {
            if (isNotFound(e)) {
                return false;
            }
            throw e;
        }
    }

    /**
     * Ensure the build root artifact exists for the given repository/tag, creating it if needed.
     * @throws AbortException if the existing build root belongs to another build
     */
    public void ensureBuildRoot(String repository, String tag, BuildOwner owner) throws AbortException {
        ContainerRef ref = ref(repository, tag);
        if (exists(repository, tag)) {
            checkOwner(registry.getManifest(ref), ref, owner);
            return;
        }
        registry.pushArtifact(
                ref,
                ArtifactType.from(OrasNaming.BUILD_ROOT_ARTIFACT_TYPE),
                Annotations.ofManifest(owner.annotations()),
                Config.empty(),
                OCI.PushOptions.defaults());
        LOGGER.debug("Created build root artifact {}", ref);
    }

    /**
     * Fail if the given manifest wasn't created for the given build.
     */
    private static void checkOwner(Manifest manifest, ContainerRef ref, BuildOwner owner) throws AbortException {
        if (!owner.owns(manifest.getAnnotations())) {
            throw new AbortException("Refusing to use %s: it doesn't belong to %s".formatted(ref, owner));
        }
    }

    /**
     * Get the build root manifest of the given build.
     * @return the manifest, or {@code null} if it doesn't exist or belongs to another build
     */
    @CheckForNull
    private Manifest ownedBuildRoot(ContainerRef ref, BuildOwner owner) {
        Manifest root;
        try {
            root = registry.getManifest(ref);
        } catch (OrasException e) {
            if (isNotFound(e)) {
                return null;
            }
            throw e;
        }
        if (!owner.owns(root.getAnnotations())) {
            LOGGER.warn("Ignoring {}: it doesn't belong to {}", ref, owner);
            return null;
        }
        return root;
    }

    /**
     * Attach a single archived file as a referrer of the build root artifact.
     * @param repository the repository (sanitized job full name)
     * @param tag the build root tag
     * @param archivedPath the archived path, relative to the artifacts root (e.g. {@code "dir/file.txt"})
     * @param localFile the local file to upload
     */
    @SuppressFBWarnings("NP_NULL_ON_SOME_PATH_FROM_RETURN_VALUE")
    public void archiveFile(String repository, String tag, String archivedPath, Path localFile) {
        ContainerRef ref = ref(repository, tag);
        String fileName = localFile.getFileName().toString();
        Annotations annotations = Annotations.ofManifest(
                        new HashMap<>(Map.of(OrasNaming.ANNOTATION_ARCHIVED_PATH, archivedPath)))
                .withFileAnnotations(fileName, Map.of(Const.ANNOTATION_TITLE, archivedPath));
        registry.attachArtifact(
                ref, ArtifactType.from(OrasNaming.ARCHIVED_FILE_ARTIFACT_TYPE), annotations, LocalPath.of(localFile));
    }

    /**
     * List all files archived for the given repository/tag by querying the OCI referrers API of
     * the build root artifact digest.
     * @param owner the build the root artifact must belong to, otherwise nothing is listed
     * @param window if set, only list files created within this window
     */
    public List<ArchivedFile> listArchivedFiles(
            String repository, String tag, BuildOwner owner, @CheckForNull CreatedWindow window) {
        List<ArchivedFile> files = new ArrayList<>();
        ContainerRef ref = ref(repository, tag);
        Manifest root = ownedBuildRoot(ref, owner);
        if (root == null) {
            return files;
        }
        ContainerRef digestRef = ref.withDigest(root.getDigest());
        Referrers referrers =
                registry.getReferrers(digestRef, ArtifactType.from(OrasNaming.ARCHIVED_FILE_ARTIFACT_TYPE));
        for (ManifestDescriptor referrer : referrers.getManifests()) {
            Manifest manifest = registry.getManifest(ref.withDigest(referrer.getDigest()));
            if (manifest.getLayers().isEmpty()) {
                continue;
            }
            Map<String, String> annotations = manifest.getAnnotations() == null ? Map.of() : manifest.getAnnotations();
            if (window != null && !window.contains(parseInstant(annotations.get(Const.ANNOTATION_CREATED)))) {
                LOGGER.warn("Ignoring {}: it wasn't created during {}", referrer.getDigest(), owner);
                continue;
            }
            String path = annotations.get(OrasNaming.ANNOTATION_ARCHIVED_PATH);
            Layer layer = manifest.getLayers().get(0);
            if (path == null && layer.getAnnotations() != null) {
                path = layer.getAnnotations().get(Const.ANNOTATION_TITLE);
            }
            if (path == null) {
                continue;
            }
            files.add(new ArchivedFile(path, referrer.getDigest(), layer));
        }
        return files;
    }

    @CheckForNull
    private static Instant parseInstant(@CheckForNull String value) {
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * Find a single archived file by its path.
     * @see #listArchivedFiles(String, String, BuildOwner, CreatedWindow)
     */
    public Optional<ArchivedFile> findArchivedFile(
            String repository, String tag, BuildOwner owner, @CheckForNull CreatedWindow window, String path) {
        return listArchivedFiles(repository, tag, owner, window).stream()
                .filter(f -> f.path().equals(path))
                .findFirst();
    }

    /**
     * Open a stream to download the content of an archived file.
     */
    public InputStream openFile(String repository, ArchivedFile file) {
        return registry.fetchBlob(
                repositoryRef(repository).withDigest(file.layer().getDigest()));
    }

    /**
     * Delete the build root artifact and all its referrers.
     * @param owner the build the root artifact must belong to, otherwise nothing is deleted
     * @return {@code true} if something was deleted
     */
    public boolean delete(String repository, String tag, BuildOwner owner) {
        ContainerRef ref = ref(repository, tag);
        Manifest root = ownedBuildRoot(ref, owner);
        if (root == null) {
            return false;
        }
        ContainerRef digestRef = ref.withDigest(root.getDigest());
        Referrers referrers = registry.getReferrers(digestRef, null);
        for (ManifestDescriptor referrer : referrers.getManifests()) {
            try {
                registry.deleteManifest(ref.withDigest(referrer.getDigest()));
            } catch (OrasException e) {
                LOGGER.warn("Failed to delete referrer {} of {}", referrer.getDigest(), ref, e);
            }
        }
        registry.deleteManifest(ref);
        return true;
    }

    /**
     * Push a stash (a single tar.gz artifact) of the given build under the given repository/name.
     * @param buildTag the tag of the build root artifact of the build owning the stash
     */
    public void pushStash(String repository, String buildTag, BuildOwner owner, String name, Path tarGz) {
        pushStashTag(repository, OrasNaming.stashTag(buildTag, name), owner, tarGz);
    }

    private void pushStashTag(String repository, String tag, BuildOwner owner, Path tarGz) {
        registry.pushArtifact(
                ref(repository, tag),
                ArtifactType.from(OrasNaming.STASH_ARTIFACT_TYPE),
                Annotations.ofManifest(owner.annotations()),
                Config.empty(),
                OCI.PushOptions.defaults(),
                LocalPath.of(tarGz, "application/gzip"));
    }

    /**
     * Whether a stash exists for the given build.
     */
    public boolean hasStash(String repository, String buildTag, String name) {
        return exists(repository, OrasNaming.stashTag(buildTag, name));
    }

    /**
     * Pull the content of a stash of the given build to the given target file.
     * @throws AbortException if the stash belongs to another build
     */
    public void pullStash(String repository, String buildTag, BuildOwner owner, String name, Path target)
            throws AbortException {
        pullStashTag(repository, OrasNaming.stashTag(buildTag, name), owner, target);
    }

    private void pullStashTag(String repository, String tag, BuildOwner owner, Path target) throws AbortException {
        ContainerRef ref = ref(repository, tag);
        Manifest manifest = registry.getManifest(ref);
        checkOwner(manifest, ref, owner);
        if (manifest.getLayers().isEmpty()) {
            throw new OrasException("Stash manifest doesn't contain any layer");
        }
        Layer layer = manifest.getLayers().get(0);
        registry.fetchBlob(ref.withDigest(layer.getDigest()), target);
    }

    /**
     * Delete all stashes of the given build.
     */
    public void deleteAllStashes(String repository, String buildTag) {
        for (String tag : stashTags(repository, buildTag)) {
            try {
                registry.deleteManifest(ref(repository, tag));
            } catch (OrasException e) {
                LOGGER.warn("Failed to delete stash tag {} in {}", tag, repository, e);
            }
        }
    }

    /**
     * Copy all stashes of a build to another build.
     * @return the number of copied stashes
     */
    public int copyAllStashes(
            String repository,
            String buildTag,
            BuildOwner owner,
            String targetRepository,
            String targetBuildTag,
            BuildOwner targetOwner)
            throws IOException {
        String prefix = OrasNaming.stashTagPrefix(buildTag);
        List<String> tags = stashTags(repository, buildTag);
        for (String tag : tags) {
            String targetTag = OrasNaming.stashTagPrefix(targetBuildTag) + tag.substring(prefix.length());
            Path tmp = Files.createTempFile("oras-artifact-manager-copy-", ".tgz");
            try {
                pullStashTag(repository, tag, owner, tmp);
                pushStashTag(targetRepository, targetTag, targetOwner, tmp);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        return tags.size();
    }

    private List<String> stashTags(String repository, String buildTag) {
        List<String> tags;
        try {
            tags = registry.getTags(repositoryRef(repository)).tags();
        } catch (OrasException e) {
            if (isNotFound(e)) {
                return List.of();
            }
            throw e;
        }
        String prefix = OrasNaming.stashTagPrefix(buildTag);
        return tags.stream().filter(tag -> tag.startsWith(prefix)).toList();
    }

    /**
     * Test the connection to the registry by pushing and deleting a small artifact.
     */
    public void testConnection(String repository) throws IOException {
        Path tmpFile = Files.createTempFile("oras-artifact-manager-test-", ".txt");
        try {
            Files.writeString(tmpFile, "oras-artifact-manager-connection-test");
            ContainerRef ref = ref(repository, "connection-test");
            registry.pushArtifact(
                    ref,
                    ArtifactType.unknown(),
                    Annotations.empty(),
                    Config.empty(),
                    OCI.PushOptions.defaults(),
                    LocalPath.of(tmpFile));
            registry.deleteManifest(ref);
        } finally {
            Files.deleteIfExists(tmpFile);
        }
    }

    private static boolean isNotFound(OrasException e) {
        return Integer.valueOf(404).equals(e.getStatusCode());
    }
}
