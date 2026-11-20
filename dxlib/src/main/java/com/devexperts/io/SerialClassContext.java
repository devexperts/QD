/*
 * !++
 * QDS - Quick Data Signalling Library
 * !-
 * Copyright (C) 2002 - 2026 Devexperts LLC
 * !-
 * This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
 * If a copy of the MPL was not distributed with this file, You can obtain one at
 * http://mozilla.org/MPL/2.0/.
 * !__
 */
package com.devexperts.io;

import com.devexperts.logging.Logging;
import com.devexperts.util.LogUtil;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

/**
 * Defines context of deserialization operation. Class contains the class loader that is used to resolve
 * classes during deserialization, and (deprecated) whitelist and blacklist of class names.
 * Use {@link #getDefaultSerialContext(ClassLoader) getDefaultSerialContext} to obtain a context
 * for a given class loader.
 * Note, this class retains {@link WeakReference weak reference} to the class loader.
 *
 * <p><b>Deprecated whitelist and blacklist.</b>
 * Whitelist and blacklist can be set in different ways:
 * <ul>
 * <li>Specified in code using {@link #createSerialClassContext(ClassLoader, Collection, Collection) createSerialClassContext}</li>
 * <li>Read from class path resources {@link #DEFAULT_WHITE_LIST_NAME} and {@link #DEFAULT_BLACK_LIST_NAME}
 *     using {@link #getDefaultSerialContext(ClassLoader) getDefaultSerialContext}</li>
 * </ul>
 * Filtering classes with whitelist and blacklist is deprecated.
 * Use the Java platform security mechanism based on {@code java.io.ObjectInputFilter} instead.
 * The whitelist and blacklist are only name-based and do not cover all deserialization vectors
 * (for example, they do not constrain the depth, array sizes or reference count of the object graph).
 * The platform filter is maintained by the JDK and should be preferred for restricting classes allowed
 * during deserialization.
 *
 * <p>The serialization filtering of JEP 290 is also available on Java 8: it was backported in Java 8u121.
 * On Java 8 the API lives in the {@code sun.misc} package rather than {@code java.io}:
 * <ul>
 * <li>A process-wide filter can be configured without any code change via the {@code jdk.serialFilter}
 *     system property (or the {@code jdk.serialFilter} property in {@code conf/security/java.security}),
 *     for example {@code -Djdk.serialFilter=com.devexperts.**;java.base/*;!*} to allow only selected
 *     packages and reject everything else.</li>
 * <li>A per-stream filter can be installed programmatically with
 *     {@code sun.misc.ObjectInputFilter.Config.setObjectInputFilter(objectInputStream, filter)}, where the
 *     filter is built with {@code sun.misc.ObjectInputFilter.Config.createFilter(pattern)}.</li>
 * </ul>
 * On Java 9 and later the same mechanism is the standard {@code java.io.ObjectInputFilter}, with
 * {@code java.io.ObjectInputStream.setObjectInputFilter} for the per-stream filter and
 * {@code java.io.ObjectInputFilter.Config} for the process-wide one.
 */
public class SerialClassContext {
    /**
     * Path to the resource with classes for whitelist.
     *
     * @deprecated Filtering classes with whitelist is deprecated.
     *     Use the Java platform security mechanism based on {@code java.io.ObjectInputFilter} instead.
     *     See {@link SerialClassContext} for details.
     */
    @Deprecated
    public static final String DEFAULT_WHITE_LIST_NAME = "META-INF/SerialClassWhitelist.txt";

    /**
     * Path for resource with classes for blacklist.
     *
     * @deprecated Filtering classes with blacklist is deprecated.
     *     Use the Java platform security mechanism based on {@code java.io.ObjectInputFilter} instead.
     *     See {@link SerialClassContext} for details.
     */
    @Deprecated
    public static final String DEFAULT_BLACK_LIST_NAME = "META-INF/SerialClassBlacklist.txt";

    private static final Map<ClassLoader, SerialClassContext> defaultSerialContextMap =
        Collections.synchronizedMap(new WeakHashMap<>());

    private static final String ARRAY_PREFIX = "[";

    private static final Logging log = Logging.getLogging(SerialClassContext.class);

    /**
     * Creates serial class context with a specified class loader, whitelist, and blacklist.
     * Note, the resulting class retains {@link WeakReference weak reference} to the class loader.
     *
     * @param loader Class loader, when null uses
     *     {@link Thread#getContextClassLoader() Thread.currentThread().getContextClassLoader()}.
     * @param whiteClasses classes for whitelist.
     * @param blackClasses classes for blacklist.
     * @return serial class context.
     * @see #getDefaultSerialContext(ClassLoader)
     * @deprecated Filtering classes with whitelist and blacklist is deprecated.
     *     Use {@link #getDefaultSerialContext(ClassLoader) getDefaultSerialContext} to obtain a context
     *     for a class loader and the Java platform security mechanism based on {@code java.io.ObjectInputFilter}
     *     to restrict classes allowed during deserialization. See {@link SerialClassContext} for details.
     */
    @Deprecated
    public static SerialClassContext createSerialClassContext(ClassLoader loader, Collection<String> whiteClasses, Collection<String> blackClasses) {
        return new SerialClassContext(ClassUtil.resolveContextClassLoader(loader),
            whiteClasses == null ? StringPrefixSet.ANYTHING_SET : StringPrefixSet.valueOf(whiteClasses),
            blackClasses == null ? StringPrefixSet.NOTHING_SET : StringPrefixSet.valueOf(blackClasses));
    }

    /**
     * Returns default serial class context for the specified class loader.
     * <p>
     * This method reads whitelist and blacklist from resources using {@link ClassLoader#getResources(String)}
     * (whitelist and blacklist are deprecated, see {@link SerialClassContext} for details).
     * Note, the resulting class retains {@link WeakReference weak reference} to the class loader.
     * <p/>
     * @param loader Class loader, when null uses {@link Thread#getContextClassLoader() Thread.currentThread().getContextClassLoader()}.
     * @return serial class context.
     */
    public static SerialClassContext getDefaultSerialContext(ClassLoader loader) {
        return defaultSerialContextMap.computeIfAbsent(
            ClassUtil.resolveContextClassLoader(loader),
            SerialClassContext::readSerialClassContext);
    }

    private static SerialClassContext readSerialClassContext(ClassLoader cl) {
        StringPrefixSet whitelist = readPrefixSet(cl, DEFAULT_WHITE_LIST_NAME, StringPrefixSet.ANYTHING_SET);
        StringPrefixSet blacklist = readPrefixSet(cl, DEFAULT_BLACK_LIST_NAME, StringPrefixSet.NOTHING_SET);
        return new SerialClassContext(cl, whitelist, blacklist);
    }

    private static StringPrefixSet readPrefixSet(ClassLoader cl, String prefixSetName, StringPrefixSet def) {
        List<URL> urls;
        try {
            urls = Collections.list(cl.getResources(prefixSetName));
        } catch (IOException e) {
            return def;
        }
        if (urls.isEmpty())
            return def;
        List<String> names = new ArrayList<>();
        for (URL url : urls) {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(url.openStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = r.readLine()) != null;) {
                    // support multiple names on a single line for compatibility
                    names.addAll(Arrays.asList(line.split(StringPrefixSet.DEFAULT_NAMES_SEPARATOR)));
                }
            } catch (IOException e) {
                log.error("Cannot read " + LogUtil.hideCredentials(url), e);
            }
        }
        return names.isEmpty() ? def : StringPrefixSet.valueOf(names);
    }

    private final StringPrefixSet whitelist;
    private final StringPrefixSet blacklist;
    private final WeakReference<ClassLoader> weakLoader;

    // Note: whitelist can be nul, blacklist cannot be
    private SerialClassContext(ClassLoader loader, StringPrefixSet whitelist, StringPrefixSet blacklist) {
        weakLoader = new WeakReference<>(loader);
        this.whitelist = whitelist;
        this.blacklist = blacklist;
    }

    /**
     * Returns whitelist of class names.
     *
     * @return whitelist of class names.
     * @deprecated Filtering classes with whitelist is deprecated.
     *     Use the Java platform security mechanism based on {@code java.io.ObjectInputFilter} instead.
     *     See {@link SerialClassContext} for details.
     */
    @Deprecated
    public List<String> getWhitelist() {
        return whitelist.getList();
    }

    /**
     * Returns blacklist of class names.
     *
     * @return blacklist of class names.
     * @deprecated Filtering classes with blacklist is deprecated.
     *     Use the Java platform security mechanism based on {@code java.io.ObjectInputFilter} instead.
     *     See {@link SerialClassContext} for details.
     */
    @Deprecated
    public List<String> getBlacklist() {
        return blacklist.getList();
    }

    /**
     * Returns class loader.
     * Note, this method retains {@link WeakReference weak reference} to the class loader.
     * This method may return null if all strong references to the class loader are lost and it was garbage collected.
     *
     * @return class loader.
     */
    public ClassLoader getClassLoader() {
        return weakLoader.get();
    }

    /**
     * Returns {@code true}, if class name contained in whitelist and not contained in blacklist.
     *
     * @param className class name.
     * @return {@code true}, if class name contained in whitelist and not contained in blacklist.
     * @throws NullPointerException if className is null.
     * @deprecated Filtering classes with whitelist and blacklist is deprecated.
     *     Use the Java platform security mechanism based on {@code java.io.ObjectInputFilter} instead.
     *     See {@link SerialClassContext} for details.
     */
    @Deprecated
    public boolean accept(String className) {
        Objects.requireNonNull(className, "className");
        if (className.startsWith(ARRAY_PREFIX))
            return true;
        if (blacklist.accept(className))
            return false;
        if (!whitelist.accept(className))
            return false;
        return true;
    }


    /**
     * Throws an {@link ClassNotFoundException} if the class not contained in whitelist or contained in blacklist.
     *
     * @param className class name.
     * @throws ClassNotFoundException if the class not contained in whitelist or contained in blacklist.
     * @throws NullPointerException   if className is null.
     * @deprecated Filtering classes with whitelist and blacklist is deprecated.
     *     Use the Java platform security mechanism based on {@code java.io.ObjectInputFilter} instead.
     *     See {@link SerialClassContext} for details.
     */
    @Deprecated
    public void check(String className) throws ClassNotFoundException {
        Objects.requireNonNull(className, "className");
        if (className.startsWith(ARRAY_PREFIX))
            return;
        if (blacklist.accept(className))
            throw new ClassNotFoundException("Class " + className + " is in the blacklist.");
        if (!whitelist.accept(className))
            throw new ClassNotFoundException("Class " + className + " is not in the whitelist.");
    }

    @Override
    public boolean equals(Object o) {
        if (this == o)
            return true;
        if (o == null || getClass() != o.getClass())
            return false;
        SerialClassContext other = (SerialClassContext) o;
        if (!whitelist.equals(other.whitelist))
            return false;
        if (!blacklist.equals(other.blacklist))
            return false;
        return Objects.equals(weakLoader.get(), other.weakLoader.get());
    }

    @Override
    public int hashCode() {
        return whitelist.hashCode() + blacklist.hashCode();
    }
}
