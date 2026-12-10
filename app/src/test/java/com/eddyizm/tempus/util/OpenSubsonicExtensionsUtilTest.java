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
}
