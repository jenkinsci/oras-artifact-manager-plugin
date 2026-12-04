package io.jenkins.plugins.oras_artifacts;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Utility helpers turning Jenkins names (job full names, build numbers, stash names) into
 * OCI-spec compliant repository/tag names.
 */
@Restricted(NoExternalUse.class)
final class OrasNaming {

    private static final String STASH_TAG_PREFIX = "stash-";

    static final String BUILD_ROOT_ARTIFACT_TYPE = "application/vnd.io.jenkins.oras-artifact-manager.build.v1+json";

    static final String ARCHIVED_FILE_ARTIFACT_TYPE = "application/vnd.io.jenkins.oras-artifact-manager.file.v1+json";

    static final String STASH_ARTIFACT_TYPE = "application/vnd.io.jenkins.oras-artifact-manager.stash.v1+json";

    static final String ANNOTATION_ARCHIVED_PATH = "io.jenkins.oras-artifact-manager.path";

    static final String ANNOTATION_JOB_FULL_NAME = "io.jenkins.oras-artifact-manager.job";

    static final String ANNOTATION_BUILD_NUMBER = "io.jenkins.oras-artifact-manager.build-number";

    static final String ANNOTATION_BUILD_TIMESTAMP = "io.jenkins.oras-artifact-manager.build-timestamp";

    private static final Pattern INVALID_SEGMENT_CHARS = Pattern.compile("[^a-z0-9._-]+");
    private static final Pattern INVALID_TAG_CHARS = Pattern.compile("[^a-zA-Z0-9._-]+");

    /**
     * Number of hex characters of the job full name SHA-256 appended to the repository name (128 bits).
     */
    private static final int JOB_HASH_LENGTH = 32;

    private OrasNaming() {}

    /**
     * Turn a Jenkins job full name (e.g. {@code "folder/My Job"}) into an OCI compliant repository name
     * (e.g. {@code "folder/my-job-<hash>"}).
     * <p>
     * Sanitizing is lossy (e.g. {@code "My Job"} and {@code "my-job"} both sanitize to {@code "my-job"}), so a
     * hash of the exact job full name is appended to keep repositories of distinct jobs apart.
     * @param jobFullName the job full name
     * @return the repository name
     */
    static String repositoryFor(String jobFullName) {
        return legacyRepositoryFor(jobFullName) + "-" + hash(jobFullName);
    }

    /**
     * The (lossy) repository name used by earlier versions, only kept to read the artifacts of builds they stored.
     * @param jobFullName the job full name
     * @return the repository name
     */
    static String legacyRepositoryFor(String jobFullName) {
        String[] segments = jobFullName.split("/");
        return String.join(
                "/", Arrays.stream(segments).map(OrasNaming::sanitizeSegment).toArray(String[]::new));
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, JOB_HASH_LENGTH);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String sanitizeSegment(String segment) {
        String lower = segment.toLowerCase(Locale.ROOT);
        String sanitized = INVALID_SEGMENT_CHARS.matcher(lower).replaceAll("-");
        sanitized = sanitized.replaceAll("^[.\\-_]+", "").replaceAll("[.\\-_]+$", "");
        return sanitized.isEmpty() ? "job" : sanitized;
    }

    /**
     * Build the tag used for a build's root artifact: the build number and timestamp, so builds of distinct jobs
     * that had the same full name (e.g. after a rename) never share a tag.
     * @param buildNumber the build number
     * @param timestamp the build timestamp
     * @return the tag
     */
    static String buildTag(int buildNumber, long timestamp) {
        return buildNumber + "-" + timestamp;
    }

    /**
     * The tag used by earlier versions for a build's root artifact: simply the build number.
     * @param buildNumber the build number
     * @return the tag
     */
    static String legacyBuildTag(int buildNumber) {
        return String.valueOf(buildNumber);
    }

    /**
     * Build the tag used for a stash of a given build.
     * @param buildTag the tag of the build owning the stash
     * @param stashName the stash name
     * @return the tag
     */
    static String stashTag(String buildTag, String stashName) {
        return stashTagPrefix(buildTag) + sanitizeTag(stashName);
    }

    /**
     * Prefix shared by the tags of all stashes of a given build.
     * @param buildTag the tag of the build owning the stashes
     * @return the prefix
     */
    static String stashTagPrefix(String buildTag) {
        return STASH_TAG_PREFIX + buildTag + "-";
    }

    private static String sanitizeTag(String name) {
        return INVALID_TAG_CHARS.matcher(name).replaceAll("-");
    }
}
