package com.eddyizm.tempus.subsonic.api.open;

import android.util.Log;

import com.eddyizm.tempus.subsonic.RetrofitClient;
import com.eddyizm.tempus.subsonic.Subsonic;
import com.eddyizm.tempus.subsonic.base.ApiResponse;

import retrofit2.Call;
import retrofit2.Retrofit;

public class OpenClient {
    private static final String TAG = "OpenClient";

    private final Subsonic subsonic;
    private final OpenService openService;
    private final OpenService similarityService;

    public OpenClient(Subsonic subsonic) {
        this.subsonic = subsonic;
        Retrofit retrofit = new RetrofitClient(subsonic).getRetrofit();
        this.openService = retrofit.create(OpenService.class);
        this.similarityService = RetrofitClient.withSimilarityTimeouts(retrofit).create(OpenService.class);
    }

    public Call<ApiResponse> getLyricsBySongId(String id) {
        Log.d(TAG, "getLyricsBySongId()");
        return openService.getLyricsBySongId(subsonic.getParams(), id);
    }

    public Call<ApiResponse> getSonicSimilarTracks(String id, int count) {
        Log.d(TAG, "getSonicSimilarTracks()");
        return similarityService.getSonicSimilarTracks(subsonic.getParams(), id, Math.max(1, count));
    }
}
