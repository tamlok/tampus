package com.eddyizm.tempus.repository;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import androidx.arch.core.executor.testing.InstantTaskExecutorRule;
import androidx.lifecycle.LiveData;

import com.eddyizm.tempus.subsonic.RetrofitClient;
import com.eddyizm.tempus.subsonic.Subsonic;
import com.eddyizm.tempus.subsonic.api.browsing.BrowsingClient;
import com.eddyizm.tempus.subsonic.api.open.OpenClient;
import com.eddyizm.tempus.subsonic.base.ApiResponse;
import com.eddyizm.tempus.subsonic.models.AlbumWithSongsID3;
import com.eddyizm.tempus.subsonic.models.Child;
import com.eddyizm.tempus.subsonic.models.Error;
import com.eddyizm.tempus.subsonic.models.ResponseStatus;
import com.eddyizm.tempus.subsonic.models.SimilarSongs;
import com.eddyizm.tempus.subsonic.models.SimilarSongs2;
import com.eddyizm.tempus.subsonic.models.SonicMatch;
import com.eddyizm.tempus.subsonic.models.SubsonicResponse;
import com.eddyizm.tempus.util.Constants.SeedType;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okio.Timeout;
import okhttp3.MediaType;
import okhttp3.ResponseBody;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;
import retrofit2.Retrofit;

public class SongRepositorySonicSimilarityTest {

    @Rule
    public final InstantTaskExecutorRule instantTaskExecutorRule = new InstantTaskExecutorRule();

    private Subsonic subsonic;
    private BrowsingClient browsingClient;
    private OpenClient openClient;

    @Before
    public void setUp() {
        subsonic = mock(Subsonic.class);
        browsingClient = mock(BrowsingClient.class);
        openClient = mock(OpenClient.class);
        when(subsonic.getBrowsingClient()).thenReturn(browsingClient);
        when(subsonic.getOpenClient()).thenReturn(openClient);
    }

    @Test
    public void similarityTimeoutsAllowSlowResponsesWithoutChangingOrdinaryRequests() {
        OkHttpClient base = new OkHttpClient.Builder()
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(2, TimeUnit.MINUTES)
                .addInterceptor(chain -> chain.proceed(chain.request()))
                .build();
        Retrofit retrofit = new Retrofit.Builder().baseUrl("https://example.invalid/").client(base).build();
        OkHttpClient similarity = (OkHttpClient) RetrofitClient.withSimilarityTimeouts(retrofit).callFactory();

        assertEquals(90_000, similarity.readTimeoutMillis());
        assertEquals(180_000, similarity.callTimeoutMillis());
        assertEquals(base.connectTimeoutMillis(), similarity.connectTimeoutMillis());
        assertEquals(base.writeTimeoutMillis(), similarity.writeTimeoutMillis());
        assertSame(base.connectionPool(), similarity.connectionPool());
        assertEquals(base.interceptors(), similarity.interceptors());
        assertEquals(30_000, base.readTimeoutMillis());
        assertEquals(120_000, base.callTimeoutMillis());
    }

    // --- extractSonicSimilarSongs tests ---

    @Test
    public void extractFiltersSeedAndNullEntriesAndPreservesOrder() {
        SonicMatch seed = sonicMatch(track("seed"), 1.0);
        SonicMatch first = sonicMatch(track("t1"), 0.95);
        SonicMatch nullEntry = sonicMatch(null, 0.90);
        SonicMatch second = sonicMatch(track("t2"), 0.80);

        Response<ApiResponse> response = sonicResponse(ResponseStatus.OK, null, Arrays.asList(seed, first, null, nullEntry, second));
        List<Child> extracted = SongRepository.extractSonicSimilarSongs(response, "seed");

        assertEquals(Arrays.asList("t1", "t2"), idsOf(extracted));
    }

    @Test
    public void extractReturnsEmptyOnHttpErrorOrSubsonicFailure() {
        Response<ApiResponse> httpError = Response.error(404, ResponseBody.create("{}", MediaType.get("application/json")));
        assertTrue(SongRepository.extractSonicSimilarSongs(httpError, "seed").isEmpty());

        Error err = new Error();
        err.setCode(70);
        Response<ApiResponse> subsonicError = sonicResponse(ResponseStatus.FAILED, err, Collections.singletonList(sonicMatch(track("t1"), 0.9)));
        assertTrue(SongRepository.extractSonicSimilarSongs(subsonicError, "seed").isEmpty());
    }

    // --- Instant Mix routing & fallback ---

    @Test
    public void trackInstantMixUsesSonicSimilarityWhenAvailable() {
        when(browsingClient.getSong("seed")).thenReturn(successCall(songResponse(track("seed"))));
        when(openClient.getSonicSimilarTracks("seed", 4)).thenReturn(
                successCall(sonicResponse(ResponseStatus.OK, null, Arrays.asList(
                        sonicMatch(track("seed"), 1.0),
                        sonicMatch(track("s1"), 0.95),
                        sonicMatch(track("s2"), 0.90),
                        sonicMatch(track("s3"), 0.85),
                        sonicMatch(track("s4"), 0.80),
                        sonicMatch(track("s5"), 0.75)
                )))
        );

        SongRepository repo = new SongRepository(() -> subsonic, () -> true);
        LiveData<List<Child>> result = repo.getInstantMix("seed", SeedType.TRACK, 4);

        // Seed + 4 sonic tracks (capped at count=4)
        assertEquals(Arrays.asList("seed", "s1", "s2", "s3", "s4"), idsOf(result.getValue()));
        verify(openClient).getSonicSimilarTracks("seed", 4);
        verify(browsingClient, never()).getSimilarSongs(anyString(), anyInt());
    }

    @Test
    public void trackInstantMixUsesLegacyWhenSonicUnavailable() {
        when(browsingClient.getSong("seed")).thenReturn(successCall(songResponse(track("seed"))));
        when(browsingClient.getSimilarSongs("seed", 4)).thenReturn(
                successCall(similarSongsResponse(Arrays.asList(track("l1"), track("l2"))))
        );

        SongRepository repo = new SongRepository(() -> subsonic, () -> false);
        LiveData<List<Child>> result = repo.getInstantMix("seed", SeedType.TRACK, 4);

        assertEquals(Arrays.asList("seed", "l1", "l2"), idsOf(result.getValue()));
        verify(openClient, never()).getSonicSimilarTracks(anyString(), anyInt());
        verify(browsingClient).getSimilarSongs("seed", 4);
    }

    @Test
    public void trackInstantMixFallsBackToLegacyOnEmptyOrFailedSonicResponse() {
        when(browsingClient.getSong("seed")).thenReturn(successCall(songResponse(track("seed"))));
        // Only seed returned -> empty after filtering
        when(openClient.getSonicSimilarTracks("seed", 4)).thenReturn(
                successCall(sonicResponse(ResponseStatus.OK, null, Collections.singletonList(sonicMatch(track("seed"), 1.0))))
        );
        when(browsingClient.getSimilarSongs("seed", 4)).thenReturn(
                successCall(similarSongsResponse(Collections.singletonList(track("legacy-1"))))
        );

        SongRepository repo = new SongRepository(() -> subsonic, () -> true);
        LiveData<List<Child>> result = repo.getInstantMix("seed", SeedType.TRACK, 4);

        assertEquals(Arrays.asList("seed", "legacy-1"), idsOf(result.getValue()));
        verify(openClient).getSonicSimilarTracks("seed", 4);
        verify(browsingClient).getSimilarSongs("seed", 4);
    }

    @Test
    public void trackInstantMixFallsBackToLegacyOnSonicTransportFailure() {
        when(browsingClient.getSong("seed")).thenReturn(successCall(songResponse(track("seed"))));
        when(openClient.getSonicSimilarTracks("seed", 4)).thenReturn(failureCall(new IOException("network")));
        when(browsingClient.getSimilarSongs("seed", 4)).thenReturn(
                successCall(similarSongsResponse(Collections.singletonList(track("legacy-net"))))
        );

        SongRepository repo = new SongRepository(() -> subsonic, () -> true);
        LiveData<List<Child>> result = repo.getInstantMix("seed", SeedType.TRACK, 4);

        assertEquals(Arrays.asList("seed", "legacy-net"), idsOf(result.getValue()));
        verify(browsingClient).getSimilarSongs("seed", 4);
    }

    @Test
    public void trackInstantMixPublishesSeedWhenSonicAndLegacyBothFail() {
        when(browsingClient.getSong("seed")).thenReturn(successCall(songResponse(track("seed"))));
        when(openClient.getSonicSimilarTracks("seed", 4)).thenReturn(failureCall(new IOException("sonic down")));
        when(browsingClient.getSimilarSongs("seed", 4)).thenReturn(failureCall(new IOException("legacy down")));

        SongRepository repo = new SongRepository(() -> subsonic, () -> true);
        LiveData<List<Child>> result = repo.getInstantMix("seed", SeedType.TRACK, 4);

        assertEquals(Collections.singletonList("seed"), idsOf(result.getValue()));
        verify(openClient).getSonicSimilarTracks("seed", 4);
        verify(browsingClient).getSimilarSongs("seed", 4);
    }

    @Test
    public void artistAndAlbumInstantMixDoNotCallSonicSimilarity() {
        when(browsingClient.getSimilarSongs2("artist-1", 6)).thenReturn(
                successCall(similarSongs2Response(Collections.singletonList(track("a1"))))
        );
        when(browsingClient.getSimilarSongs("artist-1", 6)).thenReturn(
                successCall(similarSongsResponse(Collections.singletonList(track("a2"))))
        );

        SongRepository repo = new SongRepository(() -> subsonic, () -> true);
        LiveData<List<Child>> artistMix = repo.getInstantMix("artist-1", SeedType.ARTIST, 6);
        assertEquals(Arrays.asList("a1", "a2"), idsOf(artistMix.getValue()));

        when(browsingClient.getAlbum("album-1")).thenReturn(
                successCall(albumResponse(Collections.singletonList(track("al1"))))
        );
        when(browsingClient.getSimilarSongs("album-1", 6)).thenReturn(
                successCall(similarSongsResponse(Collections.singletonList(track("al2"))))
        );
        LiveData<List<Child>> albumMix = repo.getInstantMix("album-1", SeedType.ALBUM, 6);
        assertEquals(Arrays.asList("al1", "al2"), idsOf(albumMix.getValue()));

        verify(openClient, never()).getSonicSimilarTracks(anyString(), anyInt());
    }

    // --- Continuous Mix routing & fallback ---

    @Test
    public void continuousMixUsesSonicSimilarityWhenAvailable() {
        when(openClient.getSonicSimilarTracks("seed", 2)).thenReturn(
                successCall(sonicResponse(ResponseStatus.OK, null, Arrays.asList(
                        sonicMatch(track("seed"), 1.0),
                        sonicMatch(track("c1"), 0.92),
                        sonicMatch(track("c2"), 0.88),
                        sonicMatch(track("c3"), 0.80)
                )))
        );

        SongRepository repo = new SongRepository(() -> subsonic, () -> true);
        LiveData<List<Child>> result = repo.getContinuousMix("seed", 2);

        assertEquals(Arrays.asList("c1", "c2"), idsOf(result.getValue()));
        verify(browsingClient, never()).getSimilarSongs2(anyString(), anyInt());
        verify(browsingClient, never()).getSimilarSongs(anyString(), anyInt());
    }

    @Test
    public void continuousMixFallsBackToTheSameTrackOnSonicFailure() {
        when(openClient.getSonicSimilarTracks("seed", 10)).thenReturn(failureCall(new IOException("timeout")));
        when(browsingClient.getSimilarSongs("seed", 10)).thenReturn(
                successCall(similarSongsResponse(Arrays.asList(track("fb1"), track("fb2"))))
        );

        SongRepository repo = new SongRepository(() -> subsonic, () -> true);
        LiveData<List<Child>> result = repo.getContinuousMix("seed", 10);

        assertEquals(Arrays.asList("fb1", "fb2"), idsOf(result.getValue()));
        verify(openClient).getSonicSimilarTracks("seed", 10);
        verify(browsingClient, never()).getSimilarSongs2(anyString(), anyInt());
        verify(browsingClient).getSimilarSongs("seed", 10);
    }

    @Test
    public void continuousMixUsesTrackWhenSonicIsUnavailable() {
        when(browsingClient.getSimilarSongs("seed", 10)).thenReturn(
                successCall(similarSongsResponse(Collections.singletonList(track("similar"))))
        );

        SongRepository repo = new SongRepository(() -> subsonic, () -> false);
        LiveData<List<Child>> result = repo.getContinuousMix("seed", 10);

        assertEquals(Collections.singletonList("similar"), idsOf(result.getValue()));
        verify(openClient, never()).getSonicSimilarTracks(anyString(), anyInt());
        verify(browsingClient, never()).getSimilarSongs2(anyString(), anyInt());
    }

    @Test
    public void continuousMixEmitsEmptyWhenNeitherTrackLookupSucceeds() {
        when(openClient.getSonicSimilarTracks("seed", 10)).thenReturn(
                successCall(sonicResponse(ResponseStatus.OK, null, Collections.emptyList())));
        when(browsingClient.getSimilarSongs("seed", 10)).thenReturn(failureCall(new IOException("timeout")));

        SongRepository repo = new SongRepository(() -> subsonic, () -> true);
        assertEquals(Collections.emptyList(), repo.getContinuousMix("seed", 10).getValue());
        verify(browsingClient).getSimilarSongs("seed", 10);
        verify(browsingClient, never()).getSimilarSongs2(anyString(), anyInt());
    }

    @Test
    public void continuousMixEmitsEmptyWithoutASeed() {
        SongRepository repo = new SongRepository(() -> subsonic, () -> true);
        assertEquals(Collections.emptyList(), repo.getContinuousMix("", 10).getValue());
    }

    // --- Test builders ---

    private static Child track(String id) {
        Child child = new Child(id);
        child.setTitle("Title " + id);
        return child;
    }

    private static SonicMatch sonicMatch(Child entry, Double similarity) {
        SonicMatch match = new SonicMatch();
        match.setEntry(entry);
        match.setSimilarity(similarity);
        return match;
    }

    private static Response<ApiResponse> sonicResponse(String status, Error error, List<SonicMatch> matches) {
        SubsonicResponse res = new SubsonicResponse();
        res.setStatus(status);
        res.setError(error);
        res.setSonicMatch(matches);
        ApiResponse body = new ApiResponse();
        body.setSubsonicResponse(res);
        return Response.success(body);
    }

    private static Response<ApiResponse> songResponse(Child song) {
        SubsonicResponse res = new SubsonicResponse();
        res.setStatus(ResponseStatus.OK);
        res.setSong(song);
        ApiResponse body = new ApiResponse();
        body.setSubsonicResponse(res);
        return Response.success(body);
    }

    private static Response<ApiResponse> albumResponse(List<Child> songs) {
        AlbumWithSongsID3 album = new AlbumWithSongsID3();
        album.setSongs(songs);
        SubsonicResponse res = new SubsonicResponse();
        res.setStatus(ResponseStatus.OK);
        res.setAlbum(album);
        ApiResponse body = new ApiResponse();
        body.setSubsonicResponse(res);
        return Response.success(body);
    }

    private static Response<ApiResponse> similarSongsResponse(List<Child> songs) {
        SimilarSongs similar = new SimilarSongs();
        similar.setSongs(songs);
        SubsonicResponse res = new SubsonicResponse();
        res.setStatus(ResponseStatus.OK);
        res.setSimilarSongs(similar);
        ApiResponse body = new ApiResponse();
        body.setSubsonicResponse(res);
        return Response.success(body);
    }

    private static Response<ApiResponse> similarSongs2Response(List<Child> songs) {
        SimilarSongs2 similar = new SimilarSongs2();
        similar.setSongs(songs);
        SubsonicResponse res = new SubsonicResponse();
        res.setStatus(ResponseStatus.OK);
        res.setSimilarSongs2(similar);
        ApiResponse body = new ApiResponse();
        body.setSubsonicResponse(res);
        return Response.success(body);
    }

    private static Call<ApiResponse> successCall(Response<ApiResponse> response) {
        return new ImmediateCall(response, null);
    }

    private static Call<ApiResponse> failureCall(Throwable error) {
        return new ImmediateCall(null, error);
    }

    private static final class ImmediateCall implements Call<ApiResponse> {
        private final Response<ApiResponse> response;
        private final Throwable error;

        ImmediateCall(Response<ApiResponse> response, Throwable error) {
            this.response = response;
            this.error = error;
        }

        @Override
        public void enqueue(Callback<ApiResponse> callback) {
            if (error != null) {
                callback.onFailure(this, error);
            } else {
                callback.onResponse(this, response);
            }
        }

        @Override public Response<ApiResponse> execute() { throw new UnsupportedOperationException(); }
        @Override public boolean isExecuted() { return false; }
        @Override public void cancel() {}
        @Override public boolean isCanceled() { return false; }
        @Override public Call<ApiResponse> clone() { return new ImmediateCall(response, error); }
        @Override public Request request() { return new Request.Builder().url("http://localhost/").build(); }
        @Override public Timeout timeout() { return Timeout.NONE; }
    }

    private static List<String> idsOf(List<Child> songs) {
        List<String> ids = new ArrayList<>();
        if (songs != null) {
            for (Child c : songs) {
                ids.add(c.getId());
            }
        }
        return ids;
    }
}
