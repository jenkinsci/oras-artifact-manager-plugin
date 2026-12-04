package io.jenkins.plugins.oras_artifacts;

import com.github.tomakehurst.wiremock.extension.ResponseTransformerV2;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.http.QueryParameter;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;
import land.oras.Layer;
import land.oras.Manifest;
import land.oras.utils.Const;
import land.oras.utils.SupportedAlgorithm;

/**
 * Makes WireMock behave like a minimal registry: pushed manifests (by tag or digest) and blobs are served back.
 * Requests still have to be stubbed, this only replaces the responses of the stubs once something was pushed.
 * <p>
 * WireMock transparently decompresses gzipped request bodies (e.g. stashes), losing the pushed bytes. Such blobs are
 * compressed again, and served under the digest of the new bytes: layers of served manifests are updated accordingly.
 */
final class InMemoryRegistryTransformer implements ResponseTransformerV2 {

    private static final Pattern MANIFEST = Pattern.compile("(/v2/.+/manifests/)[^/]+");
    private static final Pattern BLOB = Pattern.compile("/v2/.+/blobs/(sha256:[0-9a-f]+)");
    private static final Pattern BLOB_UPLOAD = Pattern.compile("/v2/.+/blobs/uploads/.*");
    private static final Pattern REFERRERS = Pattern.compile("(/v2/.+/)referrers/(sha256:[0-9a-f]+)");

    private final Map<String, byte[]> manifests = new ConcurrentHashMap<>();
    private final Map<String, byte[]> blobs = new ConcurrentHashMap<>();

    /** Pushed digest to the digest of the blob compressed again. */
    private final Map<String, String> recompressed = new ConcurrentHashMap<>();

    @Override
    public String getName() {
        return "in-memory-registry";
    }

    @Override
    public boolean applyGlobally() {
        return true;
    }

    @Override
    public Response transform(Response response, ServeEvent serveEvent) {
        Request request = serveEvent.getRequest();
        String path = URI.create(request.getUrl()).getPath();
        String method = request.getMethod().getName();
        if ("POST".equals(method) && BLOB_UPLOAD.matcher(path).matches()) {
            QueryParameter digest = request.queryParameter("digest");
            if (digest.isPresent()) {
                byte[] body = request.getBody();
                if (!digest.firstValue().equals(SupportedAlgorithm.SHA256.digest(body))) {
                    body = gzip(body);
                    recompressed.put(digest.firstValue(), SupportedAlgorithm.SHA256.digest(body));
                }
                blobs.put(SupportedAlgorithm.SHA256.digest(body), body);
            }
            return response;
        }
        Matcher manifest = MANIFEST.matcher(path);
        if (manifest.matches()) {
            if ("PUT".equals(method)) {
                byte[] body = request.getBody();
                manifests.put(path, body);
                manifests.put(manifest.group(1) + SupportedAlgorithm.SHA256.digest(body), body);
                Manifest pushed = Manifest.fromJson(new String(body, StandardCharsets.UTF_8));
                if (pushed.getSubject() == null) {
                    return response;
                }
                return Response.Builder.like(response)
                        .but()
                        .headers(response.getHeaders()
                                .plus(new HttpHeader(
                                        Const.OCI_SUBJECT_HEADER,
                                        pushed.getSubject().getDigest())))
                        .build();
            }
            return serve(
                    response, method, withRecompressedLayers(manifests.get(path)), Const.DEFAULT_MANIFEST_MEDIA_TYPE);
        }
        Matcher referrers = REFERRERS.matcher(path);
        if (referrers.matches() && "GET".equals(method)) {
            return referrers(response, referrers.group(1) + "manifests/sha256:", referrers.group(2));
        }
        Matcher blob = BLOB.matcher(path);
        if (blob.matches()) {
            return serve(response, method, blobs.get(blob.group(1)), "application/octet-stream");
        }
        return response;
    }

    private static byte[] gzip(byte[] content) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    private byte[] withRecompressedLayers(byte[] body) {
        if (body == null || recompressed.isEmpty()) {
            return body;
        }
        Manifest manifest = Manifest.fromJson(new String(body, StandardCharsets.UTF_8));
        List<Layer> layers = manifest.getLayers().stream()
                .map(layer -> {
                    String digest = recompressed.get(layer.getDigest());
                    if (digest == null) {
                        return layer;
                    }
                    return Layer.fromDigest(digest, blobs.get(digest).length)
                            .withMediaType(layer.getMediaType())
                            .withAnnotations(layer.getAnnotations());
                })
                .toList();
        return manifest.withLayers(layers).toJson().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Serve the pushed manifests whose subject is the given digest, if any.
     */
    private Response referrers(Response response, String manifestsPath, String subject) {
        String index = manifests.entrySet().stream()
                .filter(e -> e.getKey().startsWith(manifestsPath))
                .filter(e -> {
                    Manifest manifest = Manifest.fromJson(new String(e.getValue(), StandardCharsets.UTF_8));
                    return manifest.getSubject() != null
                            && subject.equals(manifest.getSubject().getDigest());
                })
                .map(e -> """
                        {"mediaType":"%s","artifactType":"%s","digest":"%s","size":%d}""".formatted(
                                Const.DEFAULT_MANIFEST_MEDIA_TYPE,
                                OrasNaming.ARCHIVED_FILE_ARTIFACT_TYPE,
                                e.getKey().substring(manifestsPath.length() - "sha256:".length()),
                                e.getValue().length))
                .collect(Collectors.joining(","));
        if (index.isEmpty()) {
            return response;
        }
        byte[] body = """
                {"schemaVersion":2,"mediaType":"%s","manifests":[%s]}""".formatted(Const.DEFAULT_INDEX_MEDIA_TYPE, index).getBytes(StandardCharsets.UTF_8);
        return serve(response, "GET", body, Const.DEFAULT_INDEX_MEDIA_TYPE);
    }

    private static Response serve(Response response, String method, byte[] body, String contentType) {
        if (body == null) {
            return response;
        }
        HttpHeaders headers = new HttpHeaders(
                new HttpHeader(Const.CONTENT_TYPE_HEADER, contentType),
                new HttpHeader(Const.DOCKER_CONTENT_DIGEST_HEADER, SupportedAlgorithm.SHA256.digest(body)));
        Response.Builder builder =
                Response.Builder.like(response).but().status(200).headers(headers);
        if ("GET".equals(method)) {
            builder = builder.body(body);
        }
        return builder.build();
    }
}
