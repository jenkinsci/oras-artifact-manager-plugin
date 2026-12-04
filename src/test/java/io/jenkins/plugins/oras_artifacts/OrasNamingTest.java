package io.jenkins.plugins.oras_artifacts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class OrasNamingTest {

    @Test
    void repositoryForLowercasesAndSanitizesEachSegment() {
        assertTrue(OrasNaming.repositoryFor("folder/My Job").matches("folder/my-job-[0-9a-f]{32}"));
        assertTrue(OrasNaming.repositoryFor("A/B/C").matches("a/b/c-[0-9a-f]{32}"));
    }

    @Test
    void repositoryForReplacesInvalidCharacters() {
        assertTrue(OrasNaming.repositoryFor("job name #with$stuff").matches("job-name-with-stuff-[0-9a-f]{32}"));
    }

    @Test
    void repositoryForNeverProducesEmptySegments() {
        assertTrue(OrasNaming.repositoryFor("!!!/###").matches("job/job-[0-9a-f]{32}"));
    }

    @Test
    void repositoryForIsStable() {
        assertEquals("my-job-69bd8cf1dea768d1941ecf0a9e4b2e78", OrasNaming.repositoryFor("my-job"));
    }

    /**
     * SECURITY-4062: distinct job full names must never share an OCI repository.
     */
    @Test
    void repositoryForDoesNotCollideForDistinctJobs() {
        assertNotEquals(OrasNaming.repositoryFor("Victim Job"), OrasNaming.repositoryFor("victim-job"));
        assertNotEquals(OrasNaming.repositoryFor("Foo"), OrasNaming.repositoryFor("foo"));
        assertNotEquals(OrasNaming.repositoryFor("a/b c"), OrasNaming.repositoryFor("a/b-c"));
        assertNotEquals(OrasNaming.repositoryFor("!!!"), OrasNaming.repositoryFor("job"));
    }

    @Test
    void legacyRepositoryForIsTheSanitizedJobFullName() {
        assertEquals("folder/my-job", OrasNaming.legacyRepositoryFor("folder/My Job"));
        assertEquals("job/job", OrasNaming.legacyRepositoryFor("!!!/###"));
    }

    @Test
    void buildTagIsTheBuildNumberAndTimestamp() {
        assertEquals("42-1700000000000", OrasNaming.buildTag(42, 1_700_000_000_000L));
        assertEquals("42", OrasNaming.legacyBuildTag(42));
    }

    /**
     * SECURITY-4062: builds of distinct jobs that had the same full name (e.g. after a rename) must never share a tag.
     */
    @Test
    void buildTagDoesNotCollideForDistinctBuildsWithTheSameNumber() {
        assertNotEquals(OrasNaming.buildTag(1, 1_700_000_000_000L), OrasNaming.buildTag(1, 1_700_000_000_001L));
    }

    @Test
    void stashTagIsSanitizedAndPrefixedWithBuildTag() {
        assertEquals("stash-1-1000-my-stash", OrasNaming.stashTag("1-1000", "my-stash"));
        assertEquals("stash-1-1000-my-stash-2", OrasNaming.stashTag("1-1000", "my stash 2"));
    }

    /**
     * SECURITY-4062: stashes of distinct builds must never share an OCI tag.
     */
    @Test
    void stashTagDoesNotCollideForDistinctBuilds() {
        assertNotEquals(OrasNaming.stashTag("1-1000", "my-stash"), OrasNaming.stashTag("2-1000", "my-stash"));
        assertTrue(OrasNaming.stashTag("1-1000", "x").startsWith(OrasNaming.stashTagPrefix("1-1000")));
        assertFalse(OrasNaming.stashTag("1-10000", "x").startsWith(OrasNaming.stashTagPrefix("1-1000")));
        assertFalse(OrasNaming.stashTag("12-1000", "x").startsWith(OrasNaming.stashTagPrefix("1-1000")));
    }
}
