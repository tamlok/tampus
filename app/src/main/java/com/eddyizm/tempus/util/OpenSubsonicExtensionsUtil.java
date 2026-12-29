package com.eddyizm.tempus.util;

import com.eddyizm.tempus.subsonic.models.OpenSubsonicExtension;
import com.google.common.reflect.TypeToken;
import com.google.gson.Gson;

import java.util.List;

public class OpenSubsonicExtensionsUtil {
    private static final Gson GSON = new Gson();
    private static final java.lang.reflect.Type EXTENSION_LIST_TYPE =
            new TypeToken<List<OpenSubsonicExtension>>() {}.getType();

    private static final class CachedExtensions {
        final String rawJson;
        final List<OpenSubsonicExtension> extensions;

        CachedExtensions(String rawJson, List<OpenSubsonicExtension> extensions) {
            this.rawJson = rawJson;
            this.extensions = extensions;
        }
    }

    private static volatile CachedExtensions cachedExtensions;

    static List<OpenSubsonicExtension> parseExtensionsCached(String rawJson) {
        if (rawJson == null) return null;
        CachedExtensions snapshot = cachedExtensions;
        if (snapshot != null && rawJson.equals(snapshot.rawJson)) {
            return snapshot.extensions;
        }
        List<OpenSubsonicExtension> parsed = GSON.fromJson(rawJson, EXTENSION_LIST_TYPE);
        cachedExtensions = new CachedExtensions(rawJson, parsed);
        return parsed;
    }

    private static List<OpenSubsonicExtension> getOpenSubsonicExtensions() {
        if (!Preferences.isOpenSubsonic()) return null;
        return parseExtensionsCached(Preferences.getOpenSubsonicExtensions());
    }

    private static OpenSubsonicExtension getOpenSubsonicExtension(String extensionName) {
        List<OpenSubsonicExtension> extensions = getOpenSubsonicExtensions();
        if (extensions == null || extensionName == null) return null;

        for (OpenSubsonicExtension extension : extensions) {
            if (extension != null && extensionName.equals(extension.getName())) {
                return extension;
            }
        }
        return null;
    }
    static boolean hasExtensionVersion(List<OpenSubsonicExtension> extensions, String extensionName, int expectedVersion) {
        if (extensions == null || extensionName == null) return false;

        for (OpenSubsonicExtension extension : extensions) {
            if (extension == null || !extensionName.equals(extension.getName())) continue;
            List<Integer> versions = extension.getVersions();
            if (versions == null) continue;
            for (Integer version : versions) {
                if (version != null && version == expectedVersion) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean isTranscodeOffsetExtensionAvailable() {
        return getOpenSubsonicExtension("transcodeOffset") != null;
    }

    public static boolean isFormPostExtensionAvailable() {
        return getOpenSubsonicExtension("formPost") != null;
    }

    public static boolean isSongLyricsExtensionAvailable() {
        return getOpenSubsonicExtension("songLyrics") != null;
    }

    public static boolean isSonicSimilarityExtensionAvailable() {
        return hasExtensionVersion(getOpenSubsonicExtensions(), "sonicSimilarity", 1);
    }

    public static boolean isPlaybackReportExtensionAvailable() {
        return getOpenSubsonicExtension("playbackReport") != null;
    }
}
