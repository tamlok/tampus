package com.eddyizm.tempus.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.eddyizm.tempus.subsonic.models.Child;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public class MediaManagerQueueDedupTest {

    private static Child song(String id) {
        return new Child(id);
    }

    @Test
    public void filterNewItems_dropsExistingAndInternalDuplicatesPreservingOrder() {
        Set<String> existing = new HashSet<>(Arrays.asList("a", "b"));
        List<Child> batch = Arrays.asList(song("b"), song("c"), song("a"), song("d"), song("c"), song("e"));

        List<Child> filtered = MediaManager.filterNewItems(batch, existing);
        List<String> ids = filtered.stream().map(Child::getId).collect(Collectors.toList());

        assertEquals(Arrays.asList("c", "d", "e"), ids);
    }

    @Test
    public void filterNewItems_handlesNullAndAllDuplicates() {
        assertTrue(MediaManager.filterNewItems(null, Collections.singleton("a")).isEmpty());
        assertTrue(MediaManager.filterNewItems(
                Arrays.asList(song("a"), song("a")),
                Collections.singleton("a")
        ).isEmpty());
    }
}
