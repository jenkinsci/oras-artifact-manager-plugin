package io.jenkins.plugins.oras_artifacts;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.created;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.head;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import hudson.AbortException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import land.oras.ArtifactType;
import land.oras.Config;
import land.oras.Layer;
import land.oras.Manifest;
import land.oras.Registry;
import land.oras.utils.Const;
import land.oras.utils.SupportedAlgorithm;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests {@link RegistryClient} against a WireMock stand-in registry, following the same style used
 * by the ORAS Java SDK test suite ({@code RegistryWireMockTest}).
 *
 * <p>Note: {@code Registry#getDescriptor} (used to check existence and read manifests) always
 * issues a {@code HEAD} request first, followed by a {@code GET}; every manifest stub below is
 * therefore registered for both methods.
 */
@WireMockTest
class RegistryClientWireMockTest {

    private static final String REPOSITORY = "folder/my-job";
    private static final String JOB_FULL_NAME = "folder/My Job";
    private static final int BUILD_NUMBER = 1;
    private static final long TIMESTAMP = 1_700_000_000_000L;
    private static final String BUILD_TAG = OrasNaming.buildTag(BUILD_NUMBER, TIMESTAMP);
    private static final BuildOwner OWNER = new BuildOwner(JOB_FULL_NAME, BUILD_NUMBER, TIMESTAMP);

    /** Annotations of artifacts created for the given build, started at {@link #TIMESTAMP}. */
    private static Map<String, String> owner(String jobFullName, int buildNumber) {
        return new BuildOwner(jobFullName, buildNumber, TIMESTAMP).annotations();
    }

    private RegistryClient client(WireMockRuntimeInfo wmRuntimeInfo) {
        Registry registry = Registry.Builder.builder()
                .insecure()
                .withRegistry("localhost:%d".formatted(wmRuntimeInfo.getHttpPort()))
                .build();
        return new RegistryClient(registry);
    }

    private static String manifestPath(String tag) {
        return "/v2/%s/manifests/%s".formatted(REPOSITORY, tag);
    }

    private static String digestOf(Manifest manifest) {
        return SupportedAlgorithm.SHA256.digest(manifest.toJson().getBytes(StandardCharsets.UTF_8));
    }

    /** Registers a HEAD+GET pair returning 404 for the given manifest URL. */
    private static void stubManifestNotFound(WireMock wireMock, String path) {
        wireMock.register(head(urlEqualTo(path)).willReturn(notFound()));
        wireMock.register(get(urlEqualTo(path)).willReturn(notFound()));
    }

    /** Registers a HEAD+GET pair returning the given manifest for the given manifest URL. */
    private static void stubManifestFound(WireMock wireMock, String path, Manifest manifest) {
        String digest = digestOf(manifest);
        wireMock.register(head(urlEqualTo(path))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_MANIFEST_MEDIA_TYPE)
                        .withHeader(Const.DOCKER_CONTENT_DIGEST_HEADER, digest)));
        wireMock.register(get(urlEqualTo(path))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_MANIFEST_MEDIA_TYPE)
                        .withHeader(Const.DOCKER_CONTENT_DIGEST_HEADER, digest)
                        .withBody(manifest.toJson())));
    }

    @Test
    void ensureBuildRootCreatesRootWhenMissing(WireMockRuntimeInfo wmRuntimeInfo) throws IOException {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        String scenario = "buildRoot";
        String manifestPath = manifestPath(BUILD_TAG);
        Manifest rootManifest = Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.BUILD_ROOT_ARTIFACT_TYPE))
                .withConfig(Config.empty());
        String digest = digestOf(rootManifest);

        // Before creation: both HEAD and GET report the root is missing.
        wireMock.register(head(urlEqualTo(manifestPath))
                .inScenario(scenario)
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(notFound()));
        wireMock.register(get(urlEqualTo(manifestPath))
                .inScenario(scenario)
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(notFound()));

        // Blob push for the empty config: never exists, accepted via single POST.
        wireMock.register(head(urlPathMatching("/v2/.*/blobs/sha256:.*")).willReturn(notFound()));
        wireMock.register(post(urlPathMatching("/v2/.*/blobs/uploads/.*")).willReturn(created()));

        // Manifest push succeeds and moves the scenario forward.
        wireMock.register(put(urlEqualTo(manifestPath))
                .inScenario(scenario)
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(created())
                .willSetStateTo("created"));

        // After creation: both HEAD and GET report the root now exists.
        wireMock.register(head(urlEqualTo(manifestPath))
                .inScenario(scenario)
                .whenScenarioStateIs("created")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_MANIFEST_MEDIA_TYPE)
                        .withHeader(Const.DOCKER_CONTENT_DIGEST_HEADER, digest)));
        wireMock.register(get(urlEqualTo(manifestPath))
                .inScenario(scenario)
                .whenScenarioStateIs("created")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_MANIFEST_MEDIA_TYPE)
                        .withHeader(Const.DOCKER_CONTENT_DIGEST_HEADER, digest)
                        .withBody(rootManifest.toJson())));

        RegistryClient client = client(wmRuntimeInfo);
        client.ensureBuildRoot(REPOSITORY, BUILD_TAG, OWNER);

        wireMock.verify(WireMock.putRequestedFor(urlEqualTo(manifestPath))
                .withRequestBody(WireMock.containing(OrasNaming.ANNOTATION_JOB_FULL_NAME))
                .withRequestBody(WireMock.containing(JOB_FULL_NAME)));
    }

    @Test
    void ensureBuildRootIsANoopWhenRootAlreadyExists(WireMockRuntimeInfo wmRuntimeInfo) throws IOException {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        String manifestPath = manifestPath(BUILD_TAG);
        Manifest rootManifest = Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.BUILD_ROOT_ARTIFACT_TYPE))
                .withAnnotations(owner(JOB_FULL_NAME, BUILD_NUMBER));
        stubManifestFound(wireMock, manifestPath, rootManifest);

        RegistryClient client = client(wmRuntimeInfo);
        client.ensureBuildRoot(REPOSITORY, BUILD_TAG, OWNER);

        wireMock.verify(0, WireMock.putRequestedFor(WireMock.urlMatching(".*")));
    }

    /**
     * SECURITY-4062: an existing build root created for another job must not be reused.
     */
    @Test
    void ensureBuildRootRejectsRootOfAnotherJob(WireMockRuntimeInfo wmRuntimeInfo) {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        String manifestPath = manifestPath(BUILD_TAG);
        Manifest rootManifest = Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.BUILD_ROOT_ARTIFACT_TYPE))
                .withAnnotations(owner("folder/my-job", BUILD_NUMBER));
        stubManifestFound(wireMock, manifestPath, rootManifest);

        RegistryClient client = client(wmRuntimeInfo);
        assertThrows(AbortException.class, () -> client.ensureBuildRoot(REPOSITORY, BUILD_TAG, OWNER));

        wireMock.verify(0, WireMock.putRequestedFor(WireMock.urlMatching(".*")));
    }

    @Test
    void ensureBuildRootRejectsRootWithoutOwner(WireMockRuntimeInfo wmRuntimeInfo) {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        Manifest rootManifest =
                Manifest.empty().withArtifactType(ArtifactType.from(OrasNaming.BUILD_ROOT_ARTIFACT_TYPE));
        stubManifestFound(wireMock, manifestPath(BUILD_TAG), rootManifest);

        RegistryClient client = client(wmRuntimeInfo);
        assertThrows(AbortException.class, () -> client.ensureBuildRoot(REPOSITORY, BUILD_TAG, OWNER));
    }

    @Test
    void listArchivedFilesParsesReferrers(WireMockRuntimeInfo wmRuntimeInfo) {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        String manifestPath = manifestPath(BUILD_TAG);

        Manifest rootManifest = Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.BUILD_ROOT_ARTIFACT_TYPE))
                .withAnnotations(owner(JOB_FULL_NAME, BUILD_NUMBER));
        stubManifestFound(wireMock, manifestPath, rootManifest);
        String rootDigest = digestOf(rootManifest);

        String referrersPath = "/v2/%s/referrers/%s".formatted(REPOSITORY, rootDigest);
        Manifest fileManifest = Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.ARCHIVED_FILE_ARTIFACT_TYPE))
                .withAnnotations(Map.of(OrasNaming.ANNOTATION_ARCHIVED_PATH, "out/hello.txt"))
                .withLayers(List.of(Layer.fromDigest("sha256:" + "e".repeat(64), 11)
                        .withAnnotations(Map.of(Const.ANNOTATION_TITLE, "out/hello.txt"))));
        String fileDigest = digestOf(fileManifest);
        String referrersJson = """
                {"mediaType":"application/vnd.oci.image.index.v1+json","manifests":\
                [{"mediaType":"application/vnd.oci.image.manifest.v1+json",\
                "artifactType":"%s",\
                "digest":"%s","size":123}]}""".formatted(OrasNaming.ARCHIVED_FILE_ARTIFACT_TYPE, fileDigest);
        wireMock.register(get(urlPathMatching(java.util.regex.Pattern.quote(referrersPath) + ".*"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_INDEX_MEDIA_TYPE)
                        .withBody(referrersJson)));

        String fileManifestPath = "/v2/%s/manifests/%s".formatted(REPOSITORY, fileDigest);
        stubManifestFound(wireMock, fileManifestPath, fileManifest);

        RegistryClient client = client(wmRuntimeInfo);
        List<RegistryClient.ArchivedFile> files = client.listArchivedFiles(REPOSITORY, BUILD_TAG, OWNER, null);

        assertEquals(1, files.size());
        assertEquals("out/hello.txt", files.get(0).path());
        assertEquals(fileDigest, files.get(0).manifestDigest());
    }

    @Test
    void listArchivedFilesReturnsEmptyWhenRootDoesNotExist(WireMockRuntimeInfo wmRuntimeInfo) {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        stubManifestNotFound(wireMock, manifestPath(BUILD_TAG));

        RegistryClient client = client(wmRuntimeInfo);
        assertTrue(client.listArchivedFiles(REPOSITORY, BUILD_TAG, OWNER, null).isEmpty());
        assertFalse(client.exists(REPOSITORY, BUILD_TAG));
    }

    @Test
    void deleteRemovesRootAndReferrers(WireMockRuntimeInfo wmRuntimeInfo) {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        String manifestPath = manifestPath(BUILD_TAG);
        Manifest rootManifest = Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.BUILD_ROOT_ARTIFACT_TYPE))
                .withAnnotations(owner(JOB_FULL_NAME, BUILD_NUMBER));
        stubManifestFound(wireMock, manifestPath, rootManifest);
        String rootDigest = digestOf(rootManifest);

        String referrerDigest = "sha256:" + "b".repeat(64);
        String referrersJson = """
                {"mediaType":"application/vnd.oci.image.index.v1+json","manifests":\
                [{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"%s","size":1}]}""".formatted(referrerDigest);
        wireMock.register(get(urlPathMatching("/v2/.*/referrers/.*"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_INDEX_MEDIA_TYPE)
                        .withBody(referrersJson)));

        wireMock.register(delete(urlEqualTo("/v2/%s/manifests/%s".formatted(REPOSITORY, referrerDigest)))
                .willReturn(aResponse().withStatus(202)));
        wireMock.register(
                delete(urlEqualTo(manifestPath)).willReturn(aResponse().withStatus(202)));

        RegistryClient client = client(wmRuntimeInfo);
        assertTrue(client.delete(REPOSITORY, BUILD_TAG, OWNER));

        wireMock.verify(
                WireMock.deleteRequestedFor(urlEqualTo("/v2/%s/manifests/%s".formatted(REPOSITORY, referrerDigest))));
        wireMock.verify(WireMock.deleteRequestedFor(urlEqualTo(manifestPath)));
    }

    @Test
    void deleteReturnsFalseWhenNothingToDelete(WireMockRuntimeInfo wmRuntimeInfo) {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        stubManifestNotFound(wireMock, manifestPath(BUILD_TAG));

        RegistryClient client = client(wmRuntimeInfo);
        assertFalse(client.delete(REPOSITORY, BUILD_TAG, OWNER));
    }

    /**
     * Stubs a stash manifest (with a single layer whose content is {@code content}) at the given tag.
     */
    private static void stubStash(WireMock wireMock, String stashTag, Map<String, String> annotations, byte[] content) {
        String contentDigest = SupportedAlgorithm.SHA256.digest(content);
        Manifest stashManifest = Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.STASH_ARTIFACT_TYPE))
                .withAnnotations(annotations)
                .withLayers(
                        List.of(Layer.fromDigest(contentDigest, content.length).withMediaType("application/gzip")));
        stubManifestFound(wireMock, manifestPath(stashTag), stashManifest);
        wireMock.register(get(urlEqualTo("/v2/%s/blobs/%s".formatted(REPOSITORY, contentDigest)))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.DOCKER_CONTENT_DIGEST_HEADER, contentDigest)
                        .withBody(content)));
    }

    @Test
    void pushAndPullStashRoundTrip(WireMockRuntimeInfo wmRuntimeInfo, @TempDir Path tempDir) throws IOException {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        String stashTag = OrasNaming.stashTag(BUILD_TAG, "my-stash");
        String manifestPath = manifestPath(stashTag);

        wireMock.register(head(urlPathMatching("/v2/.*/blobs/sha256:.*")).willReturn(notFound()));
        wireMock.register(post(urlPathMatching("/v2/.*/blobs/uploads/.*")).willReturn(created()));
        wireMock.register(put(urlEqualTo(manifestPath)).willReturn(created()));

        Path tarGz = Files.createFile(tempDir.resolve("stash.tar.gz"));
        Files.writeString(tarGz, "fake-tar-gz-content");
        stubStash(wireMock, stashTag, owner(JOB_FULL_NAME, BUILD_NUMBER), Files.readAllBytes(tarGz));

        RegistryClient client = client(wmRuntimeInfo);
        client.pushStash(REPOSITORY, BUILD_TAG, OWNER, "my-stash", tarGz);
        assertTrue(client.hasStash(REPOSITORY, BUILD_TAG, "my-stash"));
        wireMock.verify(WireMock.putRequestedFor(urlEqualTo(manifestPath))
                .withRequestBody(WireMock.containing(OrasNaming.ANNOTATION_BUILD_TIMESTAMP)));

        Path downloaded = tempDir.resolve("downloaded.tar.gz");
        client.pullStash(REPOSITORY, BUILD_TAG, OWNER, "my-stash", downloaded);
        assertEquals("fake-tar-gz-content", Files.readString(downloaded));
    }

    /**
     * SECURITY-4062: a stash pushed by another job must not be unstashed.
     */
    @Test
    void pullStashRejectsStashOfAnotherJob(WireMockRuntimeInfo wmRuntimeInfo, @TempDir Path tempDir) {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        String stashTag = OrasNaming.stashTag(BUILD_TAG, "my-stash");
        stubStash(
                wireMock,
                stashTag,
                owner("folder/my-job", BUILD_NUMBER),
                "attacker-content".getBytes(StandardCharsets.UTF_8));

        RegistryClient client = client(wmRuntimeInfo);
        Path downloaded = tempDir.resolve("downloaded.tar.gz");
        assertThrows(
                AbortException.class, () -> client.pullStash(REPOSITORY, BUILD_TAG, OWNER, "my-stash", downloaded));
        assertFalse(Files.exists(downloaded));
        wireMock.verify(0, WireMock.getRequestedFor(urlPathMatching("/v2/.*/blobs/.*")));
    }

    /** Stubs the tag list of {@link #REPOSITORY}. */
    private static void stubTags(WireMock wireMock, String... tags) {
        String json = Arrays.stream(tags).map("\"%s\""::formatted).collect(Collectors.joining(","));
        wireMock.register(get(urlPathEqualTo("/v2/%s/tags/list".formatted(REPOSITORY)))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, "application/json")
                        .withBody("""
                                {"name":"%s","tags":[%s]}""".formatted(REPOSITORY, json))));
    }

    @Test
    void deleteAllStashesOnlyDeletesStashesOfTheBuild(WireMockRuntimeInfo wmRuntimeInfo) {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        String stashTag = OrasNaming.stashTag(BUILD_TAG, "a");
        stubTags(
                wireMock,
                BUILD_TAG,
                stashTag,
                OrasNaming.stashTag(OrasNaming.buildTag(BUILD_NUMBER, TIMESTAMP + 1), "a"),
                OrasNaming.stashTag(OrasNaming.buildTag(12, TIMESTAMP), "a"),
                "stash-a");
        wireMock.register(delete(urlPathMatching("/v2/.*/manifests/.*"))
                .willReturn(aResponse().withStatus(202)));

        RegistryClient client = client(wmRuntimeInfo);
        client.deleteAllStashes(REPOSITORY, BUILD_TAG);

        wireMock.verify(1, WireMock.deleteRequestedFor(urlPathMatching("/v2/.*/manifests/.*")));
        wireMock.verify(WireMock.deleteRequestedFor(urlEqualTo(manifestPath(stashTag))));
    }

    @Test
    void copyAllStashesCopiesStashesOfTheBuildToTheTargetBuild(WireMockRuntimeInfo wmRuntimeInfo) throws IOException {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        String targetBuildTag = OrasNaming.buildTag(5, TIMESTAMP);
        String otherStashTag = OrasNaming.stashTag(OrasNaming.buildTag(2, TIMESTAMP), "b");
        stubTags(wireMock, BUILD_TAG, OrasNaming.stashTag(BUILD_TAG, "a"), otherStashTag);
        wireMock.register(head(urlPathMatching("/v2/.*/blobs/sha256:.*")).willReturn(notFound()));
        wireMock.register(post(urlPathMatching("/v2/.*/blobs/uploads/.*")).willReturn(created()));
        String targetStashTag = OrasNaming.stashTag(targetBuildTag, "a");
        wireMock.register(put(urlEqualTo(manifestPath(targetStashTag))).willReturn(created()));
        // The pushed manifest is read back by the ORAS SDK
        stubStash(wireMock, targetStashTag, owner("folder/Other", 5), "stash-content".getBytes(StandardCharsets.UTF_8));
        stubStash(
                wireMock,
                OrasNaming.stashTag(BUILD_TAG, "a"),
                owner(JOB_FULL_NAME, BUILD_NUMBER),
                "stash-content".getBytes(StandardCharsets.UTF_8));

        RegistryClient client = client(wmRuntimeInfo);
        assertEquals(
                1,
                client.copyAllStashes(
                        REPOSITORY,
                        BUILD_TAG,
                        OWNER,
                        REPOSITORY,
                        targetBuildTag,
                        new BuildOwner("folder/Other", 5, TIMESTAMP)));

        wireMock.verify(1, WireMock.putRequestedFor(urlPathMatching("/v2/.*/manifests/.*")));
        wireMock.verify(WireMock.putRequestedFor(urlEqualTo(manifestPath(targetStashTag)))
                .withRequestBody(WireMock.containing("folder/Other")));
        wireMock.verify(0, WireMock.getRequestedFor(urlEqualTo(manifestPath(otherStashTag))));
    }

    /**
     * Stubs a build root at {@link #BUILD_TAG} with the given annotations, referred by the given archived files.
     */
    private static void stubBuildRoot(WireMock wireMock, Map<String, String> annotations, Manifest... files) {
        Manifest rootManifest = Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.BUILD_ROOT_ARTIFACT_TYPE))
                .withAnnotations(annotations);
        stubManifestFound(wireMock, manifestPath(BUILD_TAG), rootManifest);
        String referrers = Arrays.stream(files)
                .map(file -> """
                        {"mediaType":"application/vnd.oci.image.manifest.v1+json","artifactType":"%s",\
                        "digest":"%s","size":1}""".formatted(OrasNaming.ARCHIVED_FILE_ARTIFACT_TYPE, digestOf(file)))
                .collect(Collectors.joining(","));
        wireMock.register(get(urlPathMatching(java.util.regex.Pattern.quote(
                                "/v2/%s/referrers/%s".formatted(REPOSITORY, digestOf(rootManifest)))
                        + ".*"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_INDEX_MEDIA_TYPE)
                        .withBody("""
                                {"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[%s]}""".formatted(referrers))));
        for (Manifest file : files) {
            stubManifestFound(wireMock, manifestPath(digestOf(file)), file);
        }
    }

    private static Manifest archivedFile(String path, String created) {
        return Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.ARCHIVED_FILE_ARTIFACT_TYPE))
                .withAnnotations(Map.of(OrasNaming.ANNOTATION_ARCHIVED_PATH, path, Const.ANNOTATION_CREATED, created))
                .withLayers(List.of(Layer.fromDigest("sha256:" + "e".repeat(64), 11)));
    }

    /**
     * SECURITY-4062: the files of a build root belonging to another build (e.g. a former job with the same name)
     * must not be listed.
     */
    @Test
    void listArchivedFilesIgnoresRootOfAnotherBuild(WireMockRuntimeInfo wmRuntimeInfo) {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        stubBuildRoot(
                wireMock,
                new BuildOwner(JOB_FULL_NAME, BUILD_NUMBER, TIMESTAMP + 1).annotations(),
                archivedFile("secret.txt", "2023-11-14T22:13:20Z"));

        RegistryClient client = client(wmRuntimeInfo);
        assertTrue(client.listArchivedFiles(REPOSITORY, BUILD_TAG, OWNER, null).isEmpty());
        assertFalse(client.delete(REPOSITORY, BUILD_TAG, OWNER));

        wireMock.verify(0, WireMock.getRequestedFor(urlPathMatching("/v2/.*/referrers/.*")));
        wireMock.verify(0, WireMock.deleteRequestedFor(urlPathMatching(".*")));
    }

    /**
     * SECURITY-4062: builds stored by earlier versions don't record their timestamp, and another job may have attached
     * files to their root: only files created while the build was running are listed.
     */
    @Test
    void listArchivedFilesOfLegacyBuildOnlyListsFilesCreatedInWindow(WireMockRuntimeInfo wmRuntimeInfo) {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        stubBuildRoot(
                wireMock,
                Map.of(
                        OrasNaming.ANNOTATION_JOB_FULL_NAME,
                        JOB_FULL_NAME,
                        OrasNaming.ANNOTATION_BUILD_NUMBER,
                        String.valueOf(BUILD_NUMBER)),
                archivedFile("own.txt", "2023-11-14T22:13:20Z"),
                archivedFile("other.txt", "2023-11-15T22:13:20Z"),
                archivedFile("unknown.txt", "not-a-date"));

        RegistryClient client = client(wmRuntimeInfo);
        BuildOwner legacyOwner = new BuildOwner(JOB_FULL_NAME, BUILD_NUMBER, null);
        Instant start = Instant.ofEpochMilli(TIMESTAMP);
        List<RegistryClient.ArchivedFile> files = client.listArchivedFiles(
                REPOSITORY,
                BUILD_TAG,
                legacyOwner,
                new RegistryClient.CreatedWindow(start.minusSeconds(60), start.plusSeconds(60)));

        assertEquals(
                List.of("own.txt"),
                files.stream().map(RegistryClient.ArchivedFile::path).toList());
    }

    @Test
    void openFileFetchesLayerBlob(WireMockRuntimeInfo wmRuntimeInfo) throws IOException {
        WireMock wireMock = wmRuntimeInfo.getWireMock();
        String manifestPath = manifestPath(BUILD_TAG);
        Manifest rootManifest = Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.BUILD_ROOT_ARTIFACT_TYPE))
                .withAnnotations(owner(JOB_FULL_NAME, BUILD_NUMBER));
        stubManifestFound(wireMock, manifestPath, rootManifest);

        String layerDigest = SupportedAlgorithm.SHA256.digest("hello world".getBytes(StandardCharsets.UTF_8));
        Manifest fileManifest = Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.ARCHIVED_FILE_ARTIFACT_TYPE))
                .withAnnotations(Map.of(OrasNaming.ANNOTATION_ARCHIVED_PATH, "hello.txt"))
                .withLayers(List.of(Layer.fromDigest(layerDigest, 11)));
        String fileDigest = digestOf(fileManifest);
        String referrersJson = """
                {"mediaType":"application/vnd.oci.image.index.v1+json","manifests":\
                [{"mediaType":"application/vnd.oci.image.manifest.v1+json",\
                "artifactType":"%s","digest":"%s","size":1}]}""".formatted(OrasNaming.ARCHIVED_FILE_ARTIFACT_TYPE, fileDigest);
        wireMock.register(get(urlPathMatching("/v2/.*/referrers/.*"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_INDEX_MEDIA_TYPE)
                        .withBody(referrersJson)));

        stubManifestFound(wireMock, "/v2/%s/manifests/%s".formatted(REPOSITORY, fileDigest), fileManifest);

        wireMock.register(get(urlEqualTo("/v2/%s/blobs/%s".formatted(REPOSITORY, layerDigest)))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.DOCKER_CONTENT_DIGEST_HEADER, layerDigest)
                        .withBody("hello world")));

        RegistryClient client = client(wmRuntimeInfo);
        RegistryClient.ArchivedFile file = client.findArchivedFile(REPOSITORY, BUILD_TAG, OWNER, null, "hello.txt")
                .orElseThrow();
        try (InputStream is = client.openFile(REPOSITORY, file)) {
            assertEquals("hello world", new String(is.readAllBytes()));
        }
    }
}
