package io.papermc.paperclip;

import fun.bm.morninggloryclip.IPUtil;
import fun.bm.morninggloryclip.update.AutoUpdate;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.leavesmc.leavesclip.logger.Logger;
import org.leavesmc.leavesclip.logger.SimpleLogger;
import org.leavesmc.leavesclip.mixin.*;
import fun.bm.morninggloryclip.mixin.BuiltInMixinConfigs;
import org.leavesmc.leavesclip.mixin.plugins.condition.BuildInfoInjector;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.FabricUtil;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

public final class Paperclip {
    private static final boolean ENABLE_LEAVES_PLUGIN =
            Boolean.getBoolean("morninggloryclip.enable.mixin");

    private static final String MAVEN_CENTRAL = "https://repo1.maven.org/maven2/";
    private static final String MAVEN_CENTRAL_CN = "https://maven.aliyun.com/repository/central/";
    private static final String[] EXTRA_MAVEN_REPOS = new String[]{
            "https://repo.papermc.io/repository/maven-public/",
            "https://repo.bacteriawa.com/repository/maven-public/",
            "https://repo.spongepowered.org/maven/",
    };
    private static volatile List<String> mavenRepositories;

    public static List<String> getMavenRepositories() {
        List<String> repos = mavenRepositories;
        if (repos == null) {
            synchronized (Paperclip.class) {
                repos = mavenRepositories;
                if (repos == null) {
                    final boolean useMirror = !Boolean.getBoolean("morninggloryclip.useMojangSource") && IPUtil.isChina();
                    final List<String> list = new ArrayList<>();
                    if (useMirror) {
                        list.add(MAVEN_CENTRAL_CN);
                        Collections.addAll(list, EXTRA_MAVEN_REPOS);
                        list.add(MAVEN_CENTRAL);
                    } else {
                        list.add(MAVEN_CENTRAL);
                        Collections.addAll(list, EXTRA_MAVEN_REPOS);
                    }
                    repos = mavenRepositories = List.copyOf(list);
                }
            }
        }
        return repos;
    }

    public static final Executor DOWNLOAD_EXECUTOR = Executors.newFixedThreadPool(
            Math.max(1, Integer.getInteger("morninggloryclip.downloadThreads", 8)),
            Thread.ofPlatform().name("MorninggloryClip-Download-", 0).daemon(true).factory()
    );

    public static final Logger logger = new SimpleLogger("MorninggloryClip");

    private static Set<String> disabledParts = Collections.emptySet();

    public static void main(final String[] args) {
        if (Path.of("").toAbsolutePath().toString().contains("!")) {
            System.err.println("MorninggloryClip may not run in a directory containing '!'. Please rename the affected folder.");
            System.exit(1);
        }

        disabledParts = parseDisabledParts();

        if (!Boolean.getBoolean("morninggloryclip.disable.auto-update")) {
            AutoUpdate.init();
        }

        final URL[] setupClasspathUrls = setupClasspath();
        final String mainClassName = findMainClass();
        final ClassLoader classLoader = getClassLoaderForLaunch(setupClasspathUrls);

        logger.info("Calling main method in server main class: " + mainClassName);
        final Thread runThread = generateThread(args, mainClassName, classLoader, 1);
        runThread.start();
    }

    private static Set<String> parseDisabledParts() {
        // The disable key is a MODULE. disableModule is primary; disablePart is a legacy alias.
        String value = System.getProperty("morninggloryclip.disableModule");
        if (value == null || value.isBlank()) {
            value = System.getProperty("morninggloryclip.disablePart");
        }
        if (value == null || value.isBlank()) {
            return Collections.emptySet();
        }
        final Set<String> result = Arrays.stream(value.split("[,;]\\s*"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        if (!result.isEmpty()) {
            logger.info("Disabled extend modules: " + result);
        }
        return result;
    }

    private static PatchEntry[] filterPatches(final PatchEntry[] patches) {
        if (disabledParts.isEmpty()) {
            return patches;
        }
        final PatchEntry[] filtered = Arrays.stream(patches)
                .filter(p -> p.isBasePatch() || !disabledParts.contains(p.part()))
                .toArray(PatchEntry[]::new);
        final int removed = patches.length - filtered.length;
        if (removed > 0) {
            logger.info("Filtered out " + removed + " patch(es) belonging to disabled parts.");
        }
        return filtered;
    }

    private static final String PART_STATE_FILE = ".extend-parts-state";

    /**
     * Reads the previously-active part set from the state file. If the set changed (parts were
     * toggled on/off), proactively deletes output files that were produced by now-disabled parts.
     * This makes switching deterministic rather than relying solely on hash-mismatch recovery.
     */
    private static void invalidateStalePartOutputs(final Path repoDir, final PatchEntry[] allPatches) {
        final Path stateFile = repoDir.resolve(PART_STATE_FILE).toAbsolutePath();
        if (!Files.exists(stateFile)) {
            return; // First run or no prior state
        }

        final Set<String> previousDisabled = readPartState(stateFile);
        if (previousDisabled.equals(disabledParts)) {
            return; // No change
        }

        // Parts that WERE enabled but are NOW disabled → delete their outputs
        final Set<String> newlyDisabled = new HashSet<>(disabledParts);
        // previousDisabled ⊆ enabled_before; parts newly in disabledParts were previously applied
        for (PatchEntry patch : allPatches) {
            if (patch.isBasePatch()) continue;
            if (newlyDisabled.contains(patch.part())) {
                final Path stale = repoDir.resolve(patch.location()).resolve(patch.outputPath()).toAbsolutePath();
                if (Files.exists(stale)) {
                    try {
                        Files.delete(stale);
                        logger.info("Deleted stale output for disabled part '" + patch.part() + "': " + patch.outputPath());
                    } catch (IOException e) {
                        logger.warn("Failed to delete stale output: " + stale + " (" + e.getMessage() + ")");
                    }
                }
            }
        }

        logger.info("Extend parts changed: " + previousDisabled + " -> " + disabledParts + "; invalidated affected outputs.");
    }

    private static Set<String> readPartState(final Path stateFile) {
        try {
            final String content = Files.readString(stateFile).trim();
            if (content.isEmpty() || content.equals("NONE")) {
                return Collections.emptySet();
            }
            return new HashSet<>(Arrays.asList(content.split(",")));
        } catch (IOException e) {
            return Collections.emptySet();
        }
    }

    private static void savePartState(final Path repoDir) {
        if (repoDir == null) {
            return;
        }
        final Path stateFile = repoDir.resolve(PART_STATE_FILE).toAbsolutePath();
        final Path parent = stateFile.getParent();
        if (parent == null) {
            // Relative/empty bundlerRepoDir -> nothing to persist; never NPE.
            return;
        }
        try {
            Files.createDirectories(parent);
            final String value = disabledParts.isEmpty() ? "NONE" : String.join(",", disabledParts);
            Files.writeString(stateFile, value);
        } catch (IOException e) {
            logger.warn("Failed to save part state: " + e.getMessage());
        }
    }

    private static @NotNull ClassLoader getClassLoaderForLaunch(URL[] setupClasspathUrls) {
        final Map<String, String> builtInConfigs = BuiltInMixinConfigs.discover(setupClasspathUrls, disabledParts);
        if (ENABLE_LEAVES_PLUGIN || !builtInConfigs.isEmpty()) {
            logger.info("Bootstrapping mixin environment; built-in module configurations: " + builtInConfigs);

            if (ENABLE_LEAVES_PLUGIN) {
                BuildInfoInjector.inject();
                PluginResolver.extractMixins();
                MixinJarResolver.resolveMixinJars();
            }
            overrideAsmVersion();

            System.setProperty("mixin.bootstrapService", MixinServiceKnotBootstrap.class.getName());
            System.setProperty("mixin.service", MixinServiceKnot.class.getName());

            final URL[] classpathUrls = Arrays.copyOf(setupClasspathUrls, setupClasspathUrls.length + MixinJarResolver.jarUrls.length);
            System.arraycopy(MixinJarResolver.jarUrls, 0, classpathUrls, setupClasspathUrls.length, MixinJarResolver.jarUrls.length);

            final ClassLoader parentClassLoader = Paperclip.class.getClassLoader();
            // The service must see active server resources even during bootstrap.
            MixinServiceKnot.classLoader = new URLClassLoader(classpathUrls, parentClassLoader);

            MixinBootstrap.init();
            MixinEnvironment.getDefaultEnvironment().setSide(MixinEnvironment.Side.SERVER);

            var createdClassLoader = new MixinURLClassLoader(classpathUrls, parentClassLoader);

            MixinServiceKnot.classLoader = createdClassLoader;
            Mixins.addConfiguration("mixin-extras.init.mixins.json");
            builtInConfigs.keySet().forEach(Mixins::addConfiguration);
            MixinJarResolver.mixinConfigs.forEach(Mixins::addConfiguration);
            Mixins.getConfigs().forEach(config -> {
                final String mixinConfigName = config.getName();
                final String pluginId = builtInConfigs.containsKey(mixinConfigName)
                        ? builtInConfigs.get(mixinConfigName) : MixinJarResolver.getPluginId(mixinConfigName);
                if (pluginId == null) {
                    return;
                }
                final IMixinConfig mixinConfig = config.getConfig();
                mixinConfig.decorate(FabricUtil.KEY_MOD_ID, pluginId);
                mixinConfig.decorate(FabricUtil.KEY_COMPATIBILITY, FabricUtil.COMPATIBILITY_LATEST);
            });

            logger.info("Loading accesswideners");
            AccessWidenerManager.initAccessWidener(createdClassLoader);

            return createdClassLoader;
        } else {
            return new URLClassLoader(setupClasspathUrls, Paperclip.class.getClassLoader().getParent());
        }
    }

    private static @NotNull Thread generateThread(Object args, String mainClassName, ClassLoader classLoader, int threadCount) {
        final Thread runThread = new Thread(() -> {
            try {
                final Class mainClass = Class.forName(mainClassName, true, classLoader);
                final MethodHandle mainHandle = MethodHandles.lookup()
                        .findStatic(mainClass, "main", MethodType.methodType(void.class, String[].class))
                        .asFixedArity();
                mainHandle.invoke(args);
            } catch (final Throwable t) {
                throw Util.sneakyThrow(t);
            }
            if (Boolean.getBoolean("morninggloryclip.server.restart")) {
                System.setProperty("morninggloryclip.server.restart", "false");
                logger.info("Restarting server called by server thread.");
                final Thread newThread = generateThread(args, mainClassName, classLoader, threadCount + 1);
                newThread.start();
            }
        }, "ServerMain#" + threadCount);

        runThread.setContextClassLoader(classLoader);

        return runThread;
    }

    private static URL @NotNull [] setupClasspath() {
        final var repoDir = Path.of(System.getProperty("bundlerRepoDir", ""));
        final boolean onlyUseMojangSource = Boolean.getBoolean("morninggloryclip.useMojangSource");

        final PatchEntry[] allPatches = findPatches();
        final PatchEntry[] patches = filterPatches(allPatches);

        // Invalidate stale cached outputs when the active part set changes
        invalidateStalePartOutputs(repoDir, allPatches);
        final Path baseFile;
        if (onlyUseMojangSource) {
            baseFile = getDownloadContextFromMojang(repoDir).getOutputFile(repoDir);
        } else {
            DownloadContext downloadContext = findDownloadContext(false);
            if (patches.length > 0 && downloadContext == null) {
                throw new IllegalArgumentException("patches.list file found without a corresponding original-url file");
            }

            if (downloadContext != null) {
                try {
                    downloadContext.download(repoDir);
                } catch (final IOException e) {
                    System.out.println("Failed to download jar with auto matched download context! Trying using default download context");
                    downloadContext = getDownloadContextFromMojang(repoDir);
                }
                baseFile = downloadContext.getOutputFile(repoDir);
            } else {
                baseFile = null;
            }
        }

        final Map<String, Map<String, URL>> classpathUrls = extractAndApplyPatches(baseFile, patches, repoDir);

        // Record the currently active disabled-part set for next-run comparison
        savePartState(repoDir);

        if (Boolean.getBoolean("paperclip.patchonly")) {
            System.exit(0);
        }

        final Collection<URL> versionUrls = classpathUrls.get("versions").values();
        final Collection<URL> libraryUrls = classpathUrls.get("libraries").values();
        final Collection<URL> extraUrls = findExtraClasspathUrls();

        final URL[] emptyArray = new URL[0];
        final URL[] urls = new URL[versionUrls.size() + libraryUrls.size() + extraUrls.size()];
        System.arraycopy(versionUrls.toArray(emptyArray), 0, urls, 0, versionUrls.size());
        System.arraycopy(libraryUrls.toArray(emptyArray), 0, urls, versionUrls.size(), libraryUrls.size());
        System.arraycopy(extraUrls.toArray(emptyArray), 0, urls, versionUrls.size() + libraryUrls.size(), extraUrls.size());
        return urls;
    }

    private static @NotNull DownloadContext getDownloadContextFromMojang(Path repoDir) {
        DownloadContext downloadContext = findDownloadContext(true);

        if (downloadContext == null) {
            throw new IllegalStateException("Default download context not found!");
        }

        try {
            downloadContext.download(repoDir);
        } catch (IOException ex2) {
            throw Util.fail("Failed to download original jar", ex2);
        }
        return downloadContext;
    }

    private static PatchEntry @NotNull [] findPatches() {
        final InputStream patchListStream = AutoUpdate.getResourceAsStreamFromTargetJar("/META-INF/patches.list");
        if (patchListStream == null) {
            return new PatchEntry[0];
        }

        try (patchListStream) {
            return PatchEntry.parse(new BufferedReader(new InputStreamReader(patchListStream)));
        } catch (final IOException e) {
            throw Util.fail("Failed to read patches.list file", e);
        }
    }

    private static void overrideAsmVersion() {
        try {
            Class<?> asmClass = Class.forName("org.spongepowered.asm.util.asm.ASM");
            Field minorVersionField = asmClass.getDeclaredField("implMinorVersion");
            minorVersionField.setAccessible(true);
            minorVersionField.setInt(null, 8);
        } catch (Exception e) {
            logger.error("Failed to override asm version", e);
        }
    }

    private static @NotNull String getDownloadContextFileName(boolean ignoreCountry) {
        final String base = "download-context";
        final String customized = System.getProperty("morninggloryclip.downloadContext");

        if (ignoreCountry) {
            return base;
        }

        if (customized != null) {
            if (customized.equals("null")) {
                return base;
            }
            return customized;
        }

        if (IPUtil.isChina()) {
            return base + "-cn";
        }

        return base;
    }

    private static DownloadContext findDownloadContext(boolean ignoreCountry) {
        String line;
        try {
            line = Util.readResourceText("/META-INF/" + getDownloadContextFileName(ignoreCountry));
        } catch (final IOException e) {
            if (ignoreCountry) {
                throw Util.fail("Failed to read download-context file", e);
            }
            try {
                line = Util.readResourceText("/META-INF/" + getDownloadContextFileName(true));
            } catch (IOException e1) {
                throw Util.fail("Failed to read download-context file", e1);
            }
        }

        return DownloadContext.parseLine(line);
    }

    private static FileEntry[] findVersionEntries() {
        return findFileEntries("versions.list");
    }

    private static FileEntry[] findLibraryEntries() {
        return findFileEntries("libraries.list");
    }

    private static FileEntry @Nullable [] findFileEntries(final String fileName) {
        final InputStream libListStream = AutoUpdate.getResourceAsStreamFromTargetJar("/META-INF/" + fileName);
        if (libListStream == null) {
            return null;
        }

        try (libListStream) {
            return FileEntry.parse(new BufferedReader(new InputStreamReader(libListStream)));
        } catch (final IOException e) {
            throw Util.fail("Failed to read " + fileName + " file", e);
        }
    }

    private static String findMainClass() {
        final String mainClassName = System.getProperty("bundlerMainClass");
        if (mainClassName != null) {
            return mainClassName;
        }

        try {
            return Util.readResourceText("/META-INF/main-class");
        } catch (final IOException e) {
            throw Util.fail("Failed to read main-class file", e);
        }
    }

    private static @NotNull Map<String, Map<String, URL>> extractAndApplyPatches(final Path originalJar, final PatchEntry[] patches, final Path repoDir) {
        if (originalJar == null && patches.length > 0) {
            throw new IllegalArgumentException("Patch data found without patch target");
        }

        final Map<String, Map<String, URL>> urls = extractFiles(patches, originalJar, repoDir);
        applyPatches(urls, patches, originalJar, repoDir);

        return urls;
    }

    private static @NotNull Map<String, Map<String, URL>> extractFiles(final PatchEntry[] patches, final Path originalJar, final Path repoDir) {
        final var urls = new HashMap<String, Map<String, URL>>();

        try {
            final FileSystem originalJarFs;
            if (originalJar == null) {
                originalJarFs = null;
            } else {
                originalJarFs = FileSystems.newFileSystem(originalJar);
            }

            try {
                final Path originalRootDir;
                if (originalJarFs == null) {
                    originalRootDir = null;
                } else {
                    originalRootDir = originalJarFs.getPath("/");
                }

                final var versionsMap = new HashMap<String, URL>();
                urls.putIfAbsent("versions", versionsMap);
                final FileEntry[] versionEntries = findVersionEntries();
                extractEntries(versionsMap, patches, originalRootDir, repoDir, versionEntries, "versions");

                final FileEntry[] libraryEntries = findLibraryEntries();
                final var librariesMap = new HashMap<String, URL>();
                urls.putIfAbsent("libraries", librariesMap);
                extractEntries(librariesMap, patches, originalRootDir, repoDir, libraryEntries, "libraries");
            } finally {
                if (originalJarFs != null) {
                    originalJarFs.close();
                }
            }
        } catch (final IOException e) {
            throw Util.fail("Failed to extract jar files", e);
        }

        return urls;
    }

    private static void extractEntries(
            final Map<String, URL> urls,
            final PatchEntry[] patches,
            final Path originalRootDir,
            final Path repoDir,
            final FileEntry[] entries,
            final String targetName
    ) throws IOException {
        if (entries == null) {
            return;
        }

        final String targetPath = "/META-INF/" + targetName;
        final Path targetDir = repoDir.resolve(targetName);

        CompletableFuture.allOf(Arrays.stream(entries).map(entry -> {
            try {
                return entry.downloadFromMvnRepo(urls, patches, targetName, originalRootDir, targetPath, targetDir);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }).toArray(CompletableFuture[]::new)).join();
    }

    private static void applyPatches(
            final Map<String, Map<String, URL>> urls,
            final PatchEntry @NotNull [] patches,
            final Path originalJar,
            final Path repoDir
    ) {
        if (patches.length == 0) {
            return;
        }
        if (originalJar == null) {
            throw new IllegalStateException("Patches provided without patch target");
        }

        // Ensure base patches are applied before part patches for correct chaining.
        final PatchEntry[] sorted = Arrays.copyOf(patches, patches.length);
        Arrays.sort(sorted, (a, b) -> Boolean.compare(b.isBasePatch(), a.isBasePatch()));

        try (final FileSystem originalFs = FileSystems.newFileSystem(originalJar)) {
            final Path originalRootDir = originalFs.getPath("/");

            for (final PatchEntry patch : sorted) {
                patch.applyPatch(urls, originalRootDir, repoDir);
            }
        } catch (final IOException e) {
            throw Util.fail("Failed to apply patches", e);
        }
    }

    private static Collection<URL> findExtraClasspathUrls() {
        String extraClasspathUrlsString = System.getProperty("paperclip.extraClasspathUrls");
        if (extraClasspathUrlsString == null) {
            return Collections.emptyList();
        }
        String[] extraClasspathStrings = extraClasspathUrlsString.split(File.pathSeparator);
        Collection<URL> extraClasspathUrls = new ArrayList<>();
        try {
            for (String extraClasspathString : extraClasspathStrings) {
                File extraClasspathFile = new File(extraClasspathString);
                extraClasspathUrls.add(extraClasspathFile.toURI().toURL());
            }
        } catch (MalformedURLException e) {
            throw Util.fail("Failed to parse extra classpath URLs", e);
        }
        return extraClasspathUrls;
    }
}
