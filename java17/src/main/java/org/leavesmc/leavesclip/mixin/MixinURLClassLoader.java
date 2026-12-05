package org.leavesmc.leavesclip.mixin;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URI;
import java.net.URLClassLoader;
import java.security.CodeSource;
import java.security.cert.Certificate;
import java.util.Objects;

public class MixinURLClassLoader extends URLClassLoader {

    private final IMixinTransformer transformer;

    public MixinURLClassLoader(URL[] urls, ClassLoader parent) {
        super(urls, parent);
        Object active = MixinEnvironment.getDefaultEnvironment().getActiveTransformer();
        if (!(active instanceof IMixinTransformer)) {
            throw new IllegalStateException("Cannot found MixinTransformer");
        }
        this.transformer = (IMixinTransformer) active;
    }

    @Override
    public @Nullable URL getResource(String name) {
        Objects.requireNonNull(name);
        URL result = findResource(name);
        return result != null ? result : super.getResource(name);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        // Mixin's API/runtime must retain its launcher identity. Server classes and dependencies
        // must come from the selected patched URLs and pass through the transformer.
        if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.")
                || name.startsWith("sun.") || name.startsWith("org.spongepowered.")
                || name.startsWith("org.objectweb.asm.") || name.startsWith("com.llamalad7.mixinextras.")
                || name.startsWith("net.fabricmc.accesswidener.") || name.startsWith("org.leavesmc.leavesclip.")
                || name.startsWith("org.leavesmc.plugin.mixin.") || name.startsWith("io.papermc.paperclip.")
                || name.startsWith("fun.bm.morninggloryclip.")) {
            return super.loadClass(name, resolve);
        }
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                if (findResource(name.replace('.', '/') + ".class") != null) {
                    loaded = findClass(name);
                } else {
                    loaded = super.loadClass(name, false);
                }
            }
            if (resolve) {
                resolveClass(loaded);
            }
            return loaded;
        }
    }

    @Override
    protected Class<?> findClass(@NotNull String name) throws ClassNotFoundException {
        String path = name.replace('.', '/') + ".class";
        URL resource = findResource(path);
        if (resource == null) {
            throw new ClassNotFoundException(name);
        }
        try (InputStream in = resource.openStream()) {

            byte[] original = in.readAllBytes();
            byte[] mixin = transformer.transformClass(MixinEnvironment.getCurrentEnvironment(), name, original);
            byte[] transformed = AccessWidenerManager.applyAccessWidener(mixin);

            var connection = resource.openConnection();
            URL source = connection instanceof JarURLConnection jarConnection
                    ? jarConnection.getJarFileURL()
                    : URI.create(resource.toExternalForm().substring(0, resource.toExternalForm().length() - path.length())).toURL();
            return defineClass(name, transformed, 0, transformed.length, new CodeSource(source, (Certificate[]) null));
        } catch (Exception e) {
            throw new ClassNotFoundException(name, e);
        }
    }
}
