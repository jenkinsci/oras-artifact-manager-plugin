package io.jenkins.plugins.oras_artifacts;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class BuildOwnerTest {

    private static final BuildOwner OWNER = new BuildOwner("folder/My Job", 1, 1000L);

    @Test
    void ownsItsOwnAnnotations() {
        assertTrue(OWNER.owns(OWNER.annotations()));
    }

    @Test
    void doesNotOwnAnnotationsOfAnotherBuild() {
        assertFalse(OWNER.owns(new BuildOwner("folder/my-job", 1, 1000L).annotations()));
        assertFalse(OWNER.owns(new BuildOwner("folder/My Job", 2, 1000L).annotations()));
        // e.g. a former job with the same name
        assertFalse(OWNER.owns(new BuildOwner("folder/My Job", 1, 1001L).annotations()));
    }

    @Test
    void doesNotOwnMissingAnnotations() {
        assertFalse(OWNER.owns(null));
        assertFalse(OWNER.owns(Map.of()));
        assertFalse(OWNER.owns(new BuildOwner("folder/My Job", 1, null).annotations()));
    }

    /**
     * Builds stored by earlier versions didn't record their timestamp.
     */
    @Test
    void legacyOwnerOnlyChecksJobAndBuildNumber() {
        BuildOwner legacy = new BuildOwner("folder/My Job", 1, null);
        assertTrue(legacy.owns(legacy.annotations()));
        assertTrue(legacy.owns(OWNER.annotations()));
        assertFalse(legacy.owns(new BuildOwner("folder/my-job", 1, null).annotations()));
    }
}
