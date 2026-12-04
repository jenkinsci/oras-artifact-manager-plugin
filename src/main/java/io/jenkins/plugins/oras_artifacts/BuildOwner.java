package io.jenkins.plugins.oras_artifacts;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import java.io.Serial;
import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Identity of the build owning a build root artifact or a stash, recorded as manifest annotations and
 * checked before any of them is used.
 *
 * @param jobFullName the full name of the job, when the build started
 * @param buildNumber the build number
 * @param timestamp the build timestamp, telling apart builds of distinct jobs that had the same full name
 *                  (e.g. after a rename), or {@code null} for builds stored by earlier versions that didn't record it
 */
@Restricted(NoExternalUse.class)
record BuildOwner(
        String jobFullName, int buildNumber, @CheckForNull Long timestamp) implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    Map<String, String> annotations() {
        Map<String, String> annotations = new HashMap<>();
        annotations.put(OrasNaming.ANNOTATION_JOB_FULL_NAME, jobFullName);
        annotations.put(OrasNaming.ANNOTATION_BUILD_NUMBER, String.valueOf(buildNumber));
        if (timestamp != null) {
            annotations.put(OrasNaming.ANNOTATION_BUILD_TIMESTAMP, String.valueOf(timestamp));
        }
        return annotations;
    }

    /**
     * Whether the given manifest annotations were recorded for this build.
     */
    boolean owns(@CheckForNull Map<String, String> annotations) {
        if (annotations == null) {
            return false;
        }
        return jobFullName.equals(annotations.get(OrasNaming.ANNOTATION_JOB_FULL_NAME))
                && String.valueOf(buildNumber).equals(annotations.get(OrasNaming.ANNOTATION_BUILD_NUMBER))
                && (timestamp == null
                        || String.valueOf(timestamp).equals(annotations.get(OrasNaming.ANNOTATION_BUILD_TIMESTAMP)));
    }

    @Override
    public String toString() {
        return jobFullName + " #" + buildNumber;
    }
}
