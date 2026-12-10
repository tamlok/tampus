package com.eddyizm.tempus.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.eddyizm.tempus.App;
import com.eddyizm.tempus.subsonic.base.ApiResponse;
import com.eddyizm.tempus.subsonic.models.Child;
import com.eddyizm.tempus.subsonic.models.Playlist;
import com.eddyizm.tempus.subsonic.models.ResponseStatus;
import com.eddyizm.tempus.subsonic.models.SubsonicResponse;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

/**
 * Standalone helper for the virtual "Favorite songs" playlist entry shown at the start of the
 * Home Playlists section. Kept decoupled from upstream Playlist/Repository classes.
 */
public final class FavoriteSongsPlaylistHelper {
    public static final String FAVORITE_SONGS_PLAYLIST_ID = "__tempus_favorite_songs__";

    private FavoriteSongsPlaylistHelper() {}

    public enum FetchStatus {
        SUCCESS,
        EMPTY,
        ERROR
    }

    public static final class FetchResult {
        @NonNull
        public final FetchStatus status;
        @NonNull
        public final List<Child> songs;

        private FetchResult(@NonNull FetchStatus status, @NonNull List<Child> songs) {
            this.status = status;
            this.songs = songs;
        }

        public static FetchResult success(@NonNull List<Child> songs) {
            return new FetchResult(FetchStatus.SUCCESS, songs);
        }

        public static FetchResult empty() {
            return new FetchResult(FetchStatus.EMPTY, Collections.emptyList());
        }

        public static FetchResult error() {
            return new FetchResult(FetchStatus.ERROR, Collections.emptyList());
        }
    }

    public interface FetchCallback {
        void onResult(@NonNull FetchResult result);
    }

    @NonNull
    public static Playlist createVirtualPlaylist(@NonNull String title) {
        return new Playlist(FAVORITE_SONGS_PLAYLIST_ID, title, 0L, null);
    }

    public static boolean isFavoriteSongsPlaylist(@Nullable Playlist playlist) {
        return playlist != null && FAVORITE_SONGS_PLAYLIST_ID.equals(playlist.getId());
    }

    @NonNull
    public static List<Playlist> prependFavoriteSongs(
            @Nullable List<Playlist> playlists,
            @NonNull Playlist favoriteEntry) {
        int capacity = (playlists != null ? playlists.size() : 0) + 1;
        List<Playlist> result = new ArrayList<>(capacity);
        result.add(favoriteEntry);
        if (playlists != null) {
            result.addAll(playlists);
        }
        return result;
    }

    @NonNull
    public static List<Child> buildShuffledQueue(@Nullable List<Child> songs) {
        return buildShuffledQueue(songs, new Random());
    }

    @NonNull
    public static List<Child> buildShuffledQueue(@Nullable List<Child> songs, @NonNull Random random) {
        if (songs == null || songs.isEmpty()) {
            return Collections.emptyList();
        }
        List<Child> shuffled = new ArrayList<>(songs);
        Collections.shuffle(shuffled, random);
        return shuffled;
    }

    @NonNull
    public static FetchResult parseStarredSongsResponse(@Nullable Response<ApiResponse> response) {
        if (response == null || !response.isSuccessful() || response.body() == null) {
            return FetchResult.error();
        }
        SubsonicResponse subsonicResponse = response.body().getSubsonicResponse();
        if (subsonicResponse == null
                || ResponseStatus.FAILED.equals(subsonicResponse.getStatus())
                || subsonicResponse.getError() != null) {
            return FetchResult.error();
        }
        if (subsonicResponse.getStarred2() == null) {
            return FetchResult.error();
        }
        List<Child> songs = subsonicResponse.getStarred2().getSongs();
        if (songs == null || songs.isEmpty()) {
            return FetchResult.empty();
        }
        return FetchResult.success(songs);
    }

    /**
     * Fetches all starred (favorite) songs from the server. Returns the active Retrofit {@link Call}
     * so the caller owns its lifetime and can cancel it on lifecycle stop.
     */
    @NonNull
    public static Call<ApiResponse> fetchAllFavoriteSongs(@NonNull FetchCallback callback) {
        Call<ApiResponse> call = App.getSubsonicClientInstance(false)
                .getAlbumSongListClient()
                .getStarred2();
        return enqueueFavoriteSongsCall(call, callback);
    }

    @NonNull
    static Call<ApiResponse> enqueueFavoriteSongsCall(
            @NonNull Call<ApiResponse> call,
            @NonNull FetchCallback callback) {
        call.enqueue(new Callback<ApiResponse>() {
            @Override
            public void onResponse(@NonNull Call<ApiResponse> call, @NonNull Response<ApiResponse> response) {
                if (call.isCanceled()) {
                    return;
                }
                callback.onResult(parseStarredSongsResponse(response));
            }

            @Override
            public void onFailure(@NonNull Call<ApiResponse> call, @NonNull Throwable t) {
                if (call.isCanceled()) {
                    return;
                }
                callback.onResult(FetchResult.error());
            }
        });
        return call;
    }
}
