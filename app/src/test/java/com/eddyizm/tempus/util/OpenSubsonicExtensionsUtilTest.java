package com.eddyizm.tempus.util;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.eddyizm.tempus.subsonic.models.OpenSubsonicExtension;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class OpenSubsonicExtensionsUtilTest {

    private static OpenSubsonicExtension ext(String name, Integer... versions) {
        OpenSubsonicExtension extension = new OpenSubsonicExtension();
        extension.setName(name);
        extension.setVersions(versions == null ? null : Arrays.asList(versions));
        return extension;
    }

    @Test
    public void matchesWhenExpectedVersionIsAdvertised() {
        assertTrue(OpenSubsonicExtensionsUtil.hasExtensionVersion(
                Collections.singletonList(ext("sonicSimilarity", 1)),
                "sonicSimilarity",
                1
        ));
        assertTrue(OpenSubsonicExtensionsUtil.hasExtensionVersion(
                Collections.singletonList(ext("sonicSimilarity", 1, 2)),
                "sonicSimilarity",
                1
        ));
    }

    @Test
    public void rejectsUnadvertisedVersion() {
        assertFalse(OpenSubsonicExtensionsUtil.hasExtensionVersion(
                Collections.singletonList(ext("sonicSimilarity", 0)),
                "sonicSimilarity",
                1
        ));
        assertFalse(OpenSubsonicExtensionsUtil.hasExtensionVersion(
                Collections.singletonList(ext("sonicSimilarity", 2)),
                "sonicSimilarity",
                1
        ));
    }

    @Test
    public void rejectsMissingOrNullExtensionsAndVersions() {
        assertFalse(OpenSubsonicExtensionsUtil.hasExtensionVersion(null, "sonicSimilarity", 1));
        assertFalse(OpenSubsonicExtensionsUtil.hasExtensionVersion(Collections.emptyList(), "sonicSimilarity", 1));
        assertFalse(OpenSubsonicExtensionsUtil.hasExtensionVersion(
                Collections.singletonList(ext("songLyrics", 1)),
                "sonicSimilarity",
                1
        ));
        assertFalse(OpenSubsonicExtensionsUtil.hasExtensionVersion(
                Arrays.asList(null, ext(null, 1), ext("sonicSimilarity", (Integer[]) null), ext("sonicSimilarity", (Integer) null)),
                "sonicSimilarity",
                1
        ));
    }

    @Test
    public void parseExtensionsCached_reusesParsedListForIdenticalRawJsonAndRefreshesOnChange() {
        String jsonA = "[{\"name\":\"transcodeOffset\",\"versions\":[1]}]";
        String jsonB = "[{\"name\":\"transcodeOffset\",\"versions\":[1]},{\"name\":\"sonicSimilarity\",\"versions\":[1]}]";

        java.util.List<OpenSubsonicExtension> first = OpenSubsonicExtensionsUtil.parseExtensionsCached(jsonA);
        java.util.List<OpenSubsonicExtension> second = OpenSubsonicExtensionsUtil.parseExtensionsCached(new String(jsonA));
        org.junit.Assert.assertNotNull(first);
        org.junit.Assert.assertSame(first, second);
        assertTrue(OpenSubsonicExtensionsUtil.hasExtensionVersion(first, "transcodeOffset", 1));

        java.util.List<OpenSubsonicExtension> updated = OpenSubsonicExtensionsUtil.parseExtensionsCached(jsonB);
        org.junit.Assert.assertNotSame(first, updated);
        assertTrue(OpenSubsonicExtensionsUtil.hasExtensionVersion(updated, "sonicSimilarity", 1));
        org.junit.Assert.assertNull(OpenSubsonicExtensionsUtil.parseExtensionsCached(null));
    }
}
