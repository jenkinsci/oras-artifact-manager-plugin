package io.jenkins.plugins.oras_artifacts;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.created;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.head;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import hudson.AbortException;
import hudson.FilePath;
import hudson.model.StreamBuildListener;
import java.io.OutputStream;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import jenkins.model.ArtifactManager;
import jenkins.model.ArtifactManagerConfiguration;
import land.oras.ArtifactType;
import land.oras.Layer;
import land.oras.Manifest;
import land.oras.utils.Const;
import land.oras.utils.SupportedAlgorithm;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.flow.StashManager;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

/**
 * End-to-end test using real jenkins rule
 */
class OrasArtifactManagerRealJenkinsTest {

    @RegisterExtension
    private final RealJenkinsExtension extension =
            new RealJenkinsExtension().withLogger("io.jenkins.plugins.oras_artifacts", Level.FINE);

    private WireMockServer wireMockServer;

    @BeforeEach
    void startWireMock() {
        wireMockServer = new WireMockServer(
                WireMockConfiguration.options().dynamicPort().extensions(new InMemoryRegistryTransformer()));
        wireMockServer.start();
    }

    @AfterEach
    void stopWireMock() {
        if (wireMockServer != null) {
            wireMockServer.stop();
        }
    }

    private static final String JOB_NAME = "archive-it";
    private static final String REPOSITORY = OrasNaming.repositoryFor(JOB_NAME);

    /**
     * Path of the root manifest of build #1 of the given repository (its tag also contains the unknown build timestamp)
     */
    private static String buildRootPath(String repository) {
        return Pattern.quote("/v2/%s/manifests/".formatted(repository)) + "1-[0-9]+";
    }

    /**
     * Registers stubs covering every call made to the registry: nothing exists until it's pushed, then
     * {@link InMemoryRegistryTransformer} serves it back.
     */
    private void stubRegistry() {
        wireMockServer.stubFor(head(urlPathMatching("/v2/.*/manifests/.*")).willReturn(notFound()));
        wireMockServer.stubFor(get(urlPathMatching("/v2/.*/manifests/.*")).willReturn(notFound()));
        wireMockServer.stubFor(put(urlPathMatching("/v2/.*/manifests/.*")).willReturn(created()));
        wireMockServer.stubFor(head(urlPathMatching("/v2/.*/blobs/sha256:.*")).willReturn(notFound()));
        wireMockServer.stubFor(get(urlPathMatching("/v2/.*/blobs/sha256:.*")).willReturn(notFound()));
        wireMockServer.stubFor(post(urlPathMatching("/v2/.*/blobs/uploads/.*")).willReturn(created()));
        wireMockServer.stubFor(get(urlPathMatching("/v2/.*/referrers/.*"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_INDEX_MEDIA_TYPE)
                        .withBody("""
                                {"schemaVersion":2,"mediaType":"%s","manifests":[]}""".formatted(Const.DEFAULT_INDEX_MEDIA_TYPE))));
    }

    @Test
    void archiveArtifactsPipelineSucceeds() throws Throwable {
        stubRegistry();
        extension.then(new ArchiveStep(wireMockServer.port(), JOB_NAME));

        // Verify the expected HTTP call sequence actually reached the (real, separate-process)
        // registry stand-in: the build root was created and the archived file was attached as a
        // referrer manifest.
        wireMockServer.verify(1, WireMock.putRequestedFor(urlPathMatching(buildRootPath(REPOSITORY))));
        wireMockServer.verify(1, WireMock.putRequestedFor(urlPathMatching("/v2/.*/manifests/sha256:.*")));
    }

    /**
     * SECURITY-4062: jobs whose names only differ by characters lost when sanitizing (here {@code "Victim Job"}
     * and {@code "victim-job"}) must archive to distinct repositories.
     */
    @Test
    void collidingJobNamesArchiveToDistinctRepositories() throws Throwable {
        String victimRepository = OrasNaming.repositoryFor("Victim Job");
        String attackerRepository = OrasNaming.repositoryFor("victim-job");
        stubRegistry();
        extension.then(new ArchiveStep(wireMockServer.port(), "Victim Job", "victim-job"));

        wireMockServer.verify(2, WireMock.putRequestedFor(urlPathMatching("/v2/.*/manifests/1-[0-9]+")));
        wireMockServer.verify(1, WireMock.putRequestedFor(urlPathMatching(buildRootPath(victimRepository))));
        wireMockServer.verify(1, WireMock.putRequestedFor(urlPathMatching(buildRootPath(attackerRepository))));
    }

    private record ArchiveStep(int wireMockPort, String... jobNames)
            implements RealJenkinsExtension.Step, Serializable {
        @Override
        public void run(JenkinsRule rule) throws Throwable {
            OrasGenericArtifactConfig config =
                    new OrasGenericArtifactConfig("localhost:%d".formatted(wireMockPort), null, null, true);
            ArtifactManagerConfiguration.get()
                    .getArtifactManagerFactories()
                    .add(new OrasArtifactManagerFactory(config));

            for (String jobName : jobNames) {
                WorkflowJob job = rule.jenkins.createProject(WorkflowJob.class, jobName);
                job.setDefinition(new CpsFlowDefinition("""
                        pipeline {
                            agent any
                            stages {
                                stage('Archive') {
                                    steps {
                                        writeFile file: 'out.txt', text: 'hello from oras-artifact-manager\\n'
                                        archiveArtifacts artifacts: 'out.txt'
                                    }
                                }
                            }
                        }
                        """, true));
                WorkflowRun build = rule.buildAndAssertSuccess(job);
                // Read back through the registry
                assertEquals(
                        List.of("out.txt"),
                        List.copyOf(build.getArtifactManager().root().list("**", null, false)));
            }
        }
    }

    private static final String STASH_NAME = "my-stash";

    @Test
    void stashAndUnstashPipelineSucceeds() throws Throwable {
        stubRegistry();
        extension.then(new StashStep(wireMockServer.port()));

        String stashPath = Pattern.quote("/v2/%s/manifests/stash-".formatted(REPOSITORY)) + "1-[0-9]+-" + STASH_NAME;
        wireMockServer.verify(1, WireMock.putRequestedFor(urlPathMatching(stashPath)));
        // At least once: RegistryClient#hasStash (existence check before unstashing) and
        // RegistryClient#pullStash (to read the manifest) both GET this same tag.
        wireMockServer.verify(WireMock.moreThanOrExactly(1), WireMock.getRequestedFor(urlPathMatching(stashPath)));
    }

    private record StashStep(int wireMockPort) implements RealJenkinsExtension.Step, Serializable {
        @Override
        public void run(JenkinsRule rule) throws Throwable {
            OrasGenericArtifactConfig config =
                    new OrasGenericArtifactConfig("localhost:%d".formatted(wireMockPort), null, null, true);
            ArtifactManagerConfiguration.get()
                    .getArtifactManagerFactories()
                    .add(new OrasArtifactManagerFactory(config));

            WorkflowJob job = rule.jenkins.createProject(WorkflowJob.class, JOB_NAME);
            job.setDefinition(new CpsFlowDefinition("""
                    pipeline {
                        agent any
                        stages {
                            stage('Stash') {
                                steps {
                                    writeFile file: 'to-stash.txt', text: 'original content before stash\\n'
                                    stash name: '%s', includes: 'to-stash.txt'
                                }
                            }
                            stage('Unstash') {
                                steps {
                                    deleteDir()
                                    unstash '%s'
                                    script {
                                        def content = readFile('to-stash.txt').trim()
                                        if (!content.equals('original content before stash')) {
                                            error("Unexpected content after unstash: '${content}'")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    """.formatted(STASH_NAME, STASH_NAME), true));
            rule.buildAndAssertSuccess(job);
        }
    }

    private static final String LEGACY_JOB_NAME = "Legacy Job";

    /**
     * Stubs the build root of build #1 of {@link #LEGACY_JOB_NAME} as stored by earlier versions, referred by the given
     * archived files.
     */
    private void stubLegacyBuildRoot(Manifest... files) {
        String repository = OrasNaming.legacyRepositoryFor(LEGACY_JOB_NAME);
        Manifest root = Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.BUILD_ROOT_ARTIFACT_TYPE))
                .withAnnotations(Map.of(
                        OrasNaming.ANNOTATION_JOB_FULL_NAME, LEGACY_JOB_NAME, OrasNaming.ANNOTATION_BUILD_NUMBER, "1"));
        stubManifest("/v2/%s/manifests/1".formatted(repository), root);
        String referrers = Arrays.stream(files)
                .map(file -> """
                        {"mediaType":"application/vnd.oci.image.manifest.v1+json","artifactType":"%s",\
                        "digest":"%s","size":1}""".formatted(OrasNaming.ARCHIVED_FILE_ARTIFACT_TYPE, digestOf(file)))
                .collect(Collectors.joining(","));
        wireMockServer.stubFor(get(urlPathMatching("/v2/%s/referrers/.*".formatted(repository)))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_INDEX_MEDIA_TYPE)
                        .withBody("""
                                {"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[%s]}""".formatted(referrers))));
        for (Manifest file : files) {
            stubManifest("/v2/%s/manifests/%s".formatted(repository, digestOf(file)), file);
        }
    }

    private void stubManifest(String path, Manifest manifest) {
        String digest = digestOf(manifest);
        wireMockServer.stubFor(head(urlEqualTo(path))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_MANIFEST_MEDIA_TYPE)
                        .withHeader(Const.DOCKER_CONTENT_DIGEST_HEADER, digest)));
        wireMockServer.stubFor(get(urlEqualTo(path))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader(Const.CONTENT_TYPE_HEADER, Const.DEFAULT_MANIFEST_MEDIA_TYPE)
                        .withHeader(Const.DOCKER_CONTENT_DIGEST_HEADER, digest)
                        .withBody(manifest.toJson())));
    }

    private static String digestOf(Manifest manifest) {
        return SupportedAlgorithm.SHA256.digest(manifest.toJson().getBytes(StandardCharsets.UTF_8));
    }

    private static Manifest archivedFile(String path, Instant created) {
        return Manifest.empty()
                .withArtifactType(ArtifactType.from(OrasNaming.ARCHIVED_FILE_ARTIFACT_TYPE))
                .withAnnotations(
                        Map.of(OrasNaming.ANNOTATION_ARCHIVED_PATH, path, Const.ANNOTATION_CREATED, created.toString()))
                .withLayers(List.of(Layer.fromDigest("sha256:" + "e".repeat(64), 11)));
    }

    /**
     * SECURITY-4062: builds stored by earlier versions keep showing the files they archived, but not those another job
     * attached to their build root, and are read-only.
     */
    @Test
    void legacyBuildIsReadOnly() throws Throwable {
        stubRegistry();
        stubLegacyBuildRoot(
                archivedFile("own.txt", Instant.now()),
                archivedFile("other.txt", Instant.parse("2020-01-01T00:00:00Z")));
        extension.then(new LegacyStep(wireMockServer.port()));
    }

    private record LegacyStep(int wireMockPort) implements RealJenkinsExtension.Step, Serializable {
        @Override
        public void run(JenkinsRule rule) throws Throwable {
            WorkflowJob job = rule.jenkins.createProject(WorkflowJob.class, LEGACY_JOB_NAME);
            job.setDefinition(new CpsFlowDefinition("echo 'hello'", true));
            WorkflowRun build = rule.buildAndAssertSuccess(job);

            // Pretend the build was stored by an earlier version
            Path buildXml = build.getRootDir().toPath().resolve("build.xml");
            Files.writeString(
                    buildXml, Files.readString(buildXml).replace("</flow-build>", """
                                    <artifactManager class="io.jenkins.plugins.oras_artifacts.OrasArtifactManager">
                                      <config>
                                        <registryUrl>localhost:%d</registryUrl>
                                        <insecure>true</insecure>
                                      </config>
                                    </artifactManager>
                                    </flow-build>""".formatted(wireMockPort)));
            rule.jenkins.reload();
            build = rule.jenkins
                    .getItemByFullName(LEGACY_JOB_NAME, WorkflowJob.class)
                    .getBuildByNumber(1);

            ArtifactManager artifactManager = build.getArtifactManager();
            assertEquals(List.of("own.txt"), List.copyOf(artifactManager.root().list("**", null, false)));

            FilePath workspace =
                    new FilePath(Files.createTempDirectory("workspace").toFile());
            StreamBuildListener listener =
                    new StreamBuildListener(OutputStream.nullOutputStream(), StandardCharsets.UTF_8);
            assertThrows(
                    AbortException.class,
                    () -> artifactManager.archive(
                            workspace, rule.createLocalLauncher(), listener, Map.of("own.txt", "own.txt")));
            assertThrows(
                    AbortException.class,
                    () -> ((StashManager.StashAwareArtifactManager) artifactManager)
                            .unstash(
                                    "my-stash", workspace, rule.createLocalLauncher(), new hudson.EnvVars(), listener));
        }
    }
}
