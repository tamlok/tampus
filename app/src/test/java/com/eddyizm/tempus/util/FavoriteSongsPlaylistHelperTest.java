package com.eddyizm.tempus.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.eddyizm.tempus.subsonic.base.ApiResponse;
import com.eddyizm.tempus.subsonic.models.Child;
import com.eddyizm.tempus.subsonic.models.Playlist;
import com.eddyizm.tempus.subsonic.models.ResponseStatus;
import com.eddyizm.tempus.subsonic.models.Starred2;
import com.eddyizm.tempus.subsonic.models.Error;
import com.eddyizm.tempus.subsonic.models.SubsonicResponse;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.MediaType;
import okhttp3.ResponseBody;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

@RunWith(JUnit4.class)
public class FavoriteSongsPlaylistHelperTest {

    @Test
    public void createAndIdentifyVirtualPlaylist() {
        Playlist virtual = FavoriteSongsPlaylistHelper.createVirtualPlaylist("Favorite songs");
        assertTrue(FavoriteSongsPlaylistHelper.isFavoriteSongsPlaylist(virtual));
        assertEquals("Favorite songs", virtual.getName());

        Playlist real = new Playlist("pl-1", "Road Trip", 120L, null);
        assertFalse(FavoriteSongsPlaylistHelper.isFavoriteSongsPlaylist(real));
        assertFalse(FavoriteSongsPlaylistHelper.isFavoriteSongsPlaylist(null));
    }

    @Test
    public void prependFavoriteSongs_placesVirtualFirstWithoutMutatingInput() {
        Playlist virtual = FavoriteSongsPlaylistHelper.createVirtualPlaylist("Favorite songs");
        Playlist p1 = new Playlist("pl-1", "A", 10L, null);
        Playlist p2 = new Playlist("pl-2", "B", 20L, null);
        List<Playlist> original = new ArrayList<>(Arrays.asList(p1, p2));

        List<Playlist> combined = FavoriteSongsPlaylistHelper.prependFavoriteSongs(original, virtual);

        assertEquals(3, combined.size());
        assertEquals(FavoriteSongsPlaylistHelper.FAVORITE_SONGS_PLAYLIST_ID, combined.get(0).getId());
        assertEquals("pl-1", combined.get(1).getId());
        assertEquals("pl-2", combined.get(2).getId());
        assertEquals(2, original.size());
    }

    @Test
    public void prependFavoriteSongs_handlesNullAndEmpty() {
        Playlist virtual = FavoriteSongsPlaylistHelper.createVirtualPlaylist("Favorite songs");

        List<Playlist> fromNull = FavoriteSongsPlaylistHelper.prependFavoriteSongs(null, virtual);
        assertEquals(1, fromNull.size());
        assertEquals(virtual, fromNull.get(0));

        List<Playlist> fromEmpty = FavoriteSongsPlaylistHelper.prependFavoriteSongs(Collections.emptyList(), virtual);
        assertEquals(1, fromEmpty.size());
        assertEquals(virtual, fromEmpty.get(0));
    }

    @Test
    public void buildShuffledQueue_shufflesCopyWithoutDroppingOrMutating() {
        List<Child> input = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Child c = new Child("song-" + i);
            c.setUserRating(1); // low-rated favorite must NOT be filtered out
            input.add(c);
        }
        List<Child> snapshot = new ArrayList<>(input);

        List<Child> shuffled = FavoriteSongsPlaylistHelper.buildShuffledQueue(input, new Random(42L));

        assertNotSame(input, shuffled);
        assertEquals(snapshot, input);
        assertEquals(input.size(), shuffled.size());

        Set<String> ids = new HashSet<>();
        for (Child c : shuffled) {
            ids.add(c.getId());
        }
        assertEquals(20, ids.size());

        // With 20 items and fixed seed, order should differ from original
        boolean differs = false;
        for (int i = 0; i < input.size(); i++) {
            if (!input.get(i).getId().equals(shuffled.get(i).getId())) {
                differs = true;
                break;
            }
        }
        assertTrue(differs);
    }

    @Test
    public void buildShuffledQueue_handlesNullAndEmpty() {
        assertTrue(FavoriteSongsPlaylistHelper.buildShuffledQueue(null).isEmpty());
        assertTrue(FavoriteSongsPlaylistHelper.buildShuffledQueue(Collections.emptyList()).isEmpty());
    }

    @Test
    public void parseStarredSongsResponse_distinguishesSuccessEmptyAndError() {
        // Success with songs
        SubsonicResponse okWithSongs = new SubsonicResponse();
        okWithSongs.setStatus(ResponseStatus.OK);
        Starred2 starredWithSongs = new Starred2();
        starredWithSongs.setSongs(Arrays.asList(new Child("s1"), new Child("s2")));
        okWithSongs.setStarred2(starredWithSongs);
        ApiResponse okBody = new ApiResponse();
        okBody.setSubsonicResponse(okWithSongs);

        FavoriteSongsPlaylistHelper.FetchResult success =
                FavoriteSongsPlaylistHelper.parseStarredSongsResponse(Response.success(okBody));
        assertEquals(FavoriteSongsPlaylistHelper.FetchStatus.SUCCESS, success.status);
        assertEquals(2, success.songs.size());

        // Success with empty starred2 songs -> EMPTY
        SubsonicResponse okEmpty = new SubsonicResponse();
        okEmpty.setStatus(ResponseStatus.OK);
        Starred2 starredEmpty = new Starred2();
        starredEmpty.setSongs(Collections.emptyList());
        okEmpty.setStarred2(starredEmpty);
        ApiResponse emptyBody = new ApiResponse();
        emptyBody.setSubsonicResponse(okEmpty);

        FavoriteSongsPlaylistHelper.FetchResult empty =
                FavoriteSongsPlaylistHelper.parseStarredSongsResponse(Response.success(emptyBody));
        assertEquals(FavoriteSongsPlaylistHelper.FetchStatus.EMPTY, empty.status);
        assertTrue(empty.songs.isEmpty());

        // Subsonic API error inside HTTP 200 -> ERROR
        SubsonicResponse failedSubsonic = new SubsonicResponse();
        failedSubsonic.setStatus(ResponseStatus.FAILED);
        Error err = new Error();
        err.setCode(40);
        err.setMessage("Wrong username or password");
        failedSubsonic.setError(err);
        ApiResponse failedBody = new ApiResponse();
        failedBody.setSubsonicResponse(failedSubsonic);

        FavoriteSongsPlaylistHelper.FetchResult apiError =
                FavoriteSongsPlaylistHelper.parseStarredSongsResponse(Response.success(failedBody));
        assertEquals(FavoriteSongsPlaylistHelper.FetchStatus.ERROR, apiError.status);

        // HTTP error -> ERROR
        Response<ApiResponse> httpError = Response.error(
                500, ResponseBody.create("server error", MediaType.parse("text/plain")));
        assertEquals(
                FavoriteSongsPlaylistHelper.FetchStatus.ERROR,
                FavoriteSongsPlaylistHelper.parseStarredSongsResponse(httpError).status);

        // Null response -> ERROR
        assertEquals(
                FavoriteSongsPlaylistHelper.FetchStatus.ERROR,
                FavoriteSongsPlaylistHelper.parseStarredSongsResponse(null).status);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void enqueueFavoriteSongsCall_ignoresCallbacksWhenCanceledAndReportsFailureAsError() {
        Call<ApiResponse> canceledCall = mock(Call.class);
        when(canceledCall.isCanceled()).thenReturn(true);
        AtomicInteger callbackCount = new AtomicInteger(0);
        doAnswer(inv -> {
            Callback<ApiResponse> cb = inv.getArgument(0);
            cb.onResponse(canceledCall, Response.success(new ApiResponse()));
            cb.onFailure(canceledCall, new IOException("canceled"));
            return null;
        }).when(canceledCall).enqueue(any());

        FavoriteSongsPlaylistHelper.enqueueFavoriteSongsCall(canceledCall, r -> callbackCount.incrementAndGet());
        assertEquals(0, callbackCount.get());

        Call<ApiResponse> failingCall = mock(Call.class);
        when(failingCall.isCanceled()).thenReturn(false);
        AtomicReference<FavoriteSongsPlaylistHelper.FetchResult> resultRef = new AtomicReference<>();
        doAnswer(inv -> {
            Callback<ApiResponse> cb = inv.getArgument(0);
            cb.onFailure(failingCall, new IOException("offline"));
            return null;
        }).when(failingCall).enqueue(any());

        FavoriteSongsPlaylistHelper.enqueueFavoriteSongsCall(failingCall, resultRef::set);
        assertEquals(FavoriteSongsPlaylistHelper.FetchStatus.ERROR, resultRef.get().status);
    }
}
