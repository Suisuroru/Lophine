package fun.bm.morninggloryclip.mixin;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Module-owned configurations from the active, patched server classpath only. */
public final class BuiltInMixinConfigs {
    private static final String MANIFEST = "META-INF/lophine/module-mixins.list";

    private BuiltInMixinConfigs() {
    }

    public static Map<String, String> discover(URL[] activeUrls, Set<String> disabledModules) {
        Map<String, String> configs = new LinkedHashMap<>();
        for (URL url : activeUrls) {
            // No parent: a manifest in the launcher or a stale full jar must not activate a module.
            try (URLClassLoader source = new URLClassLoader(new URL[]{url}, null)) {
                URL manifest = source.findResource(MANIFEST);
                if (manifest == null) {
                    continue;
                }
                try (var reader = new BufferedReader(new InputStreamReader(manifest.openStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.isBlank() || line.startsWith("#")) {
                            continue;
                        }
                        String[] fields = line.split("\t", -1);
                        if (fields.length != 2 || fields[0].isBlank() || fields[1].isBlank()) {
                            throw new IllegalStateException("Invalid module mixin entry in " + manifest + ": " + line);
                        }
                        String module = fields[0];
                        String config = fields[1];
                        if (disabledModules.contains(module)) {
                            continue;
                        }
                        if (source.findResource(config) == null) {
                            throw new IllegalStateException("Missing built-in mixin configuration " + config + " in " + url);
                        }
                        String previous = configs.putIfAbsent(config, module);
                        if (previous != null && !previous.equals(module)) {
                            throw new IllegalStateException("Mixin configuration belongs to multiple modules: " + config);
                        }
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException("Failed to read built-in module mixins from " + url, e);
            }
        }
        return configs;
    }
}
