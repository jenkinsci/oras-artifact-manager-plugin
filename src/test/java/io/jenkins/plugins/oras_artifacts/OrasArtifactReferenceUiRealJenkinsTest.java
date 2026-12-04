package io.jenkins.plugins.oras_artifacts;

import static com.github.tomakehurst.wiremock.client.WireMock.created;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.head;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.io.Serializable;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import jenkins.model.ArtifactManagerConfiguration;
import org.awaitility.Awaitility;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.DomNode;
import org.htmlunit.html.DomNodeList;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

/**
 * End-to-end UI test
 */
class OrasArtifactReferenceUiRealJenkinsTest {

    @RegisterExtension
    private final RealJenkinsExtension extension =
            new RealJenkinsExtension().withLogger("io.jenkins.plugins.oras_artifacts", Level.FINE);

    private WireMockServer wireMockServer;

    private static final String JOB_NAME = "reference-ui-it";
    // Literal (and not OrasNaming#repositoryFor) since it's also read from the remote Jenkins JVM
    private static final String REPOSITORY = "reference-ui-it-d5b738b0e611c01b62ae6ffce472ee99";
    private static final String ARCHIVED_FILE = "out.txt";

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

    /**
     * Registers stubs covering every call made to the registry: nothing exists until it's pushed, then
     * {@link InMemoryRegistryTransformer} serves it back.
     */
    private void stubArchiveFlow() {
        wireMockServer.stubFor(head(urlPathMatching("/v2/.*/manifests/.*")).willReturn(notFound()));
        wireMockServer.stubFor(get(urlPathMatching("/v2/.*/manifests/.*")).willReturn(notFound()));
        wireMockServer.stubFor(put(urlPathMatching("/v2/.*/manifests/.*")).willReturn(created()));
        wireMockServer.stubFor(head(urlPathMatching("/v2/.*/blobs/sha256:.*")).willReturn(notFound()));
        wireMockServer.stubFor(get(urlPathMatching("/v2/.*/blobs/sha256:.*")).willReturn(notFound()));
        wireMockServer.stubFor(post(urlPathMatching("/v2/.*/blobs/uploads/.*")).willReturn(created()));
        wireMockServer.stubFor(get(urlPathMatching("/v2/.*/referrers/.*")).willReturn(notFound()));
    }

    @Test
    void archivedFileIsDecoratedWithReferenceIcon() throws Throwable {
        stubArchiveFlow();
        extension.then(new ArchiveAndCheckIconStep(wireMockServer.port()));
    }

    private record ArchiveAndCheckIconStep(int wireMockPort) implements RealJenkinsExtension.Step, Serializable {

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
                            stage('Archive') {
                                steps {
                                    writeFile file: '%s', text: 'hello from oras-artifact-manager\\n'
                                    archiveArtifacts artifacts: '%s'
                                }
                            }
                        }
                    }
                    """.formatted(ARCHIVED_FILE, ARCHIVED_FILE), true));
            rule.buildAndAssertSuccess(job);

            // The JSON endpoint itself resolves the expected reference.
            try (JenkinsRule.WebClient webClient = rule.createWebClient()) {
                org.htmlunit.Page response = webClient.goTo(
                        job.getUrl() + "1/oras-artifact-manager/reference?path=" + ARCHIVED_FILE, "application/json");
                assertEquals(200, response.getWebResponse().getStatusCode());
                String body = response.getWebResponse().getContentAsString();
                assertTrue(body.contains("localhost:%d/%s@sha256:".formatted(wireMockPort, REPOSITORY)), body);
            }

            // And the build page's artifact list is decorated with the reference icon.
            try (JenkinsRule.WebClient webClient = rule.createWebClient()) {
                HtmlPage buildPage = webClient.goTo(job.getUrl() + "1/");
                waitForIcon(buildPage);

                assertReferenceIcon(buildPage, wireMockPort);
            }

            // The job overview page's "Last Successful Artifacts" summary is decorated too.
            try (JenkinsRule.WebClient webClient = rule.createWebClient()) {
                HtmlPage jobPage = webClient.goTo(job.getUrl());
                waitForIcon(jobPage);

                assertReferenceIcon(jobPage, wireMockPort);
            }
        }

        /**
         * Waits until the reference icon appears in the page, or 30 seconds elapse.
         *
         * <p>{@code waitForBackgroundJavaScript} only drains scheduled JS tasks; it does not
         * account for the async {@code fetch()} + DOM mutation lifecycle, which on a slow CI
         * machine (e.g. Windows) can take longer than expected. Awaitility polls the DOM
         * directly, which is reliable regardless of JS task scheduling.
         */
        private static void waitForIcon(HtmlPage page) {
            Awaitility.await()
                    .atMost(30, TimeUnit.SECONDS)
                    .pollInterval(200, TimeUnit.MILLISECONDS)
                    .until(() -> !page.querySelectorAll(".oras-artifact-manager-icon")
                            .isEmpty());
        }

        private void assertReferenceIcon(HtmlPage page, int wireMockPort) {
            DomNodeList<DomNode> icons = page.querySelectorAll(".oras-artifact-manager-icon");
            assertEquals(1, icons.size(), "Expected exactly one archived file to be decorated");

            DomElement icon = (DomElement) icons.get(0);
            assertEquals("svg", icon.getTagName());
            assertFalse(
                    icon.getAttribute("class").contains("jenkins-visually-hidden"),
                    "Icon must not be the visually-hidden accessibility helper");
            assertTrue(icon.getAttribute("class").contains("icon-sm"), icon.getAttribute("class"));

            DomNode previousSibling = icon.getPreviousSibling();
            assertTrue(previousSibling instanceof DomElement, "Icon must have a preceding sibling element");
            DomElement previousElement = (DomElement) previousSibling;
            assertEquals("a", previousElement.getTagName());
            assertTrue(previousElement.getAttribute("href").endsWith("/*view*/"), previousElement.getAttribute("href"));

            String expectedReference = "localhost:%d/%s@sha256:".formatted(wireMockPort, REPOSITORY);
            String tooltip = icon.getAttribute("tooltip");
            assertTrue(tooltip.contains(expectedReference), tooltip);
            assertFalse(tooltip.contains("oras pull"), tooltip);

            String style = icon.getAttribute("style");
            assertTrue(style.contains("--text-color"), style);
            assertFalse(style.contains("--link-color"), style);
            assertTrue(style.contains("important"), style);
        }
    }
}
