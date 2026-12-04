package io.jenkins.plugins.oras_artifacts;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.remoting.Callable;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serial;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import jenkins.util.VirtualFile;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * A {@link VirtualFile} view over the files archived for a single build, backed by the OCI
 * referrers of the build's root artifact.
 */
@Restricted(NoExternalUse.class)
final class OrasVirtualFile extends VirtualFile {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String repository;
    private final String tag;
    private final BuildOwner owner;

    @CheckForNull
    private final RegistryClient.CreatedWindow window;

    private final String path;

    private final transient RegistryClient client;

    /**
     * @param owner the build the root artifact must belong to
     * @param window if set, only files created within this window are visible
     */
    OrasVirtualFile(
            RegistryClient client,
            String repository,
            String tag,
            BuildOwner owner,
            @CheckForNull RegistryClient.CreatedWindow window,
            String path) {
        this.client = client;
        this.repository = repository;
        this.tag = tag;
        this.owner = owner;
        this.window = window;
        this.path = path;
    }

    private OrasVirtualFile withPath(String path) {
        return new OrasVirtualFile(client, repository, tag, owner, window, path);
    }

    private List<RegistryClient.ArchivedFile> listArchivedFiles() {
        return client.listArchivedFiles(repository, tag, owner, window);
    }

    @NonNull
    @Override
    public String getName() {
        if (path.isEmpty()) {
            return "";
        }
        int idx = path.lastIndexOf('/');
        return idx >= 0 ? path.substring(idx + 1) : path;
    }

    @NonNull
    @Override
    public URI toURI() {
        try {
            return new URI("oras", repository + ":" + tag, "/" + path, null);
        } catch (URISyntaxException e) {
            throw new RuntimeException(e);
        }
    }

    @CheckForNull
    @Override
    public URL toExternalURL() {
        return null;
    }

    @Override
    public VirtualFile getParent() {
        int idx = path.lastIndexOf('/');
        String parentPath = idx >= 0 ? path.substring(0, idx) : "";
        return withPath(parentPath);
    }

    @Override
    public boolean isDirectory() {
        if (path.isEmpty()) {
            return true;
        }
        String prefix = path + "/";
        return listArchivedFiles().stream().anyMatch(f -> f.path().startsWith(prefix));
    }

    @Override
    public boolean isFile() {
        return findFile().isPresent();
    }

    @Override
    public boolean exists() {
        return path.isEmpty() || isDirectory() || isFile();
    }

    @NonNull
    @Override
    public VirtualFile[] list() {
        String prefix = path.isEmpty() ? "" : path + "/";
        Set<String> children = new LinkedHashSet<>();
        for (RegistryClient.ArchivedFile file : listArchivedFiles()) {
            if (!file.path().startsWith(prefix)) {
                continue;
            }
            String remainder = file.path().substring(prefix.length());
            int idx = remainder.indexOf('/');
            String child = idx >= 0 ? remainder.substring(0, idx) : remainder;
            if (!child.isEmpty()) {
                children.add(prefix + child);
            }
        }
        List<VirtualFile> result = new ArrayList<>();
        for (String childPath : children) {
            result.add(withPath(childPath));
        }
        return result.toArray(new VirtualFile[0]);
    }

    @NonNull
    @Override
    public VirtualFile child(@NonNull String name) {
        String childPath = path.isEmpty() ? name : path + "/" + name;
        return withPath(childPath);
    }

    @Override
    public long length() {
        return findFile().map(f -> f.layer().getSize()).orElse(0L);
    }

    @Override
    public long lastModified() {
        return 0L;
    }

    @Override
    public boolean canRead() {
        return true;
    }

    @Override
    public InputStream open() throws IOException {
        RegistryClient.ArchivedFile file =
                findFile().orElseThrow(() -> new FileNotFoundException("No such archived file: " + path));
        return client.openFile(repository, file);
    }

    @Override
    public <V> V run(Callable<V, IOException> callable) throws IOException {
        return callable.call();
    }

    private Optional<RegistryClient.ArchivedFile> findFile() {
        if (path.isEmpty()) {
            return Optional.empty();
        }
        return listArchivedFiles().stream().filter(f -> f.path().equals(path)).findFirst();
    }
}
