package com.eddyizm.tempus.ui.fragment;

import android.content.ComponentName;
import android.os.Bundle;
import android.os.Handler;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.session.MediaBrowser;
import androidx.media3.session.SessionToken;
import androidx.annotation.StringRes;
import androidx.media3.common.MediaItem;
import androidx.recyclerview.widget.ConcatAdapter;
import androidx.recyclerview.widget.LinearLayoutManager;

import com.eddyizm.tempus.databinding.FragmentHomeTabRadioBinding;
import com.eddyizm.tempus.interfaces.ClickCallback;
import com.eddyizm.tempus.interfaces.RadioCallback;
import com.eddyizm.tempus.radio.InternetRadioEmptyAdapter;
import com.eddyizm.tempus.radio.InternetRadioHeaderAdapter;
import com.eddyizm.tempus.radio.ServerRadioHeaderAdapter;
import com.eddyizm.tempus.radio.ServerRadioPlaybackController;
import com.eddyizm.tempus.radio.ServerRadioStation;
import com.eddyizm.tempus.radio.ServerRadioStationAdapter;
import com.eddyizm.tempus.radio.ServerRadioViewModel;
import com.eddyizm.tempus.service.MediaManager;
import com.eddyizm.tempus.service.MediaService;
import com.eddyizm.tempus.ui.activity.MainActivity;
import com.eddyizm.tempus.ui.adapter.InternetRadioStationAdapter;
import com.eddyizm.tempus.ui.dialog.RadioEditorDialog;
import com.eddyizm.tempus.util.Constants;
import com.eddyizm.tempus.util.Preferences;
import com.eddyizm.tempus.viewmodel.RadioViewModel;
import com.eddyizm.tempus.viewmodel.MainViewModel;
import com.google.android.material.snackbar.Snackbar;

import java.util.Collections;
import com.google.common.util.concurrent.ListenableFuture;

@UnstableApi
public class HomeTabRadioFragment extends Fragment implements ClickCallback, RadioCallback {
    private static final String TAG = "HomeTabRadioFragment";

    private FragmentHomeTabRadioBinding bind;
    private MainActivity activity;
    private RadioViewModel radioViewModel;
    private ServerRadioViewModel serverRadioViewModel;
    private MainViewModel mainViewModel;
    private final ServerRadioPlaybackController serverRadioPlaybackController = new ServerRadioPlaybackController();

    private InternetRadioStationAdapter internetRadioStationAdapter;
    private ServerRadioStationAdapter serverRadioStationAdapter;
    private InternetRadioEmptyAdapter internetRadioEmptyAdapter;

    private ListenableFuture<MediaBrowser> mediaBrowserListenableFuture;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        activity = (MainActivity) getActivity();

        bind = FragmentHomeTabRadioBinding.inflate(inflater, container, false);
        View view = bind.getRoot();
        radioViewModel = new ViewModelProvider(requireActivity()).get(RadioViewModel.class);
        serverRadioViewModel = new ViewModelProvider(requireActivity()).get(ServerRadioViewModel.class);
        mainViewModel = new ViewModelProvider(requireActivity()).get(MainViewModel.class);

        return view;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        requireActivity().getSupportFragmentManager().setFragmentResultListener(RadioEditorDialog.REQUEST_KEY, getViewLifecycleOwner(), (requestKey, result) -> {
            onDismiss();
        });

        initRadioStationView();
    }

    @Override
    public void onStart() {
        super.onStart();

        initializeMediaBrowser();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (serverRadioViewModel != null) {
            serverRadioViewModel.reloadIfScopeChanged();
        }
    }

    @Override
    public void onPause() {
        serverRadioPlaybackController.cancelPending();
        super.onPause();
    }

    @Override
    public void onStop() {
        serverRadioPlaybackController.cancelPending();
        releaseMediaBrowser();
        super.onStop();
    }

    @Override
    public void onDestroyView() {
        serverRadioPlaybackController.cancelPending();
        super.onDestroyView();
        bind = null;
    }

    private void initRadioStationView() {
        bind.internetRadioStationRecyclerView.setLayoutManager(new LinearLayoutManager(requireContext()));
        bind.internetRadioStationRecyclerView.setHasFixedSize(true);

        ServerRadioHeaderAdapter serverRadioHeaderAdapter = new ServerRadioHeaderAdapter(() -> {
            serverRadioViewModel.refresh();
            return kotlin.Unit.INSTANCE;
        });
        serverRadioStationAdapter = new ServerRadioStationAdapter(station -> {
            onServerRadioStationClick(station);
            return kotlin.Unit.INSTANCE;
        });
        InternetRadioHeaderAdapter internetRadioHeaderAdapter = new InternetRadioHeaderAdapter(
                () -> {
                    RadioEditorDialog dialog = new RadioEditorDialog(this);
                    dialog.show(activity.getSupportFragmentManager(), null);
                    return kotlin.Unit.INSTANCE;
                },
                () -> {
                    radioViewModel.getInternetRadioStations(getViewLifecycleOwner());
                    return kotlin.Unit.INSTANCE;
                }
        );
        internetRadioStationAdapter = new InternetRadioStationAdapter(this);
        internetRadioEmptyAdapter = new InternetRadioEmptyAdapter(() -> {
            Preferences.setRadioSectionHidden();
            return kotlin.Unit.INSTANCE;
        });

        ConcatAdapter concatAdapter = new ConcatAdapter(
                serverRadioHeaderAdapter,
                serverRadioStationAdapter,
                internetRadioHeaderAdapter,
                internetRadioStationAdapter,
                internetRadioEmptyAdapter
        );
        bind.internetRadioStationRecyclerView.setAdapter(concatAdapter);

        serverRadioViewModel.getStations().observe(getViewLifecycleOwner(), stations -> {
            serverRadioStationAdapter.setItems(stations != null ? stations : Collections.emptyList());
        });

        mainViewModel.getActiveMusicFolderId().observe(getViewLifecycleOwner(), folderId -> {
            serverRadioPlaybackController.cancelPending();
            serverRadioViewModel.reloadIfScopeChanged();
        });

        radioViewModel.getInternetRadioStations(getViewLifecycleOwner()).observe(getViewLifecycleOwner(), internetRadioStations -> {
            if (internetRadioStations == null) {
                internetRadioStationAdapter.setItems(Collections.emptyList());
                internetRadioEmptyAdapter.setVisible(false);
            } else {
                internetRadioStationAdapter.setItems(internetRadioStations);
                internetRadioEmptyAdapter.setVisible(internetRadioStations.isEmpty());
            }
        });
    }

    private void onServerRadioStationClick(ServerRadioStation station) {
        serverRadioPlaybackController.playStation(station, new ServerRadioPlaybackController.Host() {
            @Override
            public boolean isActive() {
                return isAdded() && bind != null && getViewLifecycleOwner().getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED);
            }

            @Nullable
            @Override
            public ListenableFuture<MediaBrowser> getMediaBrowserFuture() {
                return mediaBrowserListenableFuture;
            }

            @Nullable
            @Override
            public String getCurrentPlayingTrackId() {
                if (mediaBrowserListenableFuture != null && mediaBrowserListenableFuture.isDone()) {
                    try {
                        MediaBrowser browser = mediaBrowserListenableFuture.get();
                        MediaItem current = browser.getCurrentMediaItem();
                        return current != null ? current.mediaId : null;
                    } catch (Exception ignored) {
                        return null;
                    }
                }
                return null;
            }

            @Override
            public void onPlaybackStarted() {
                if (activity != null) {
                    activity.setBottomSheetInPeek(true);
                }
            }

            @Override
            public void showMessage(@StringRes int messageRes) {
                if (activity != null && activity.bind != null) {
                    Snackbar.make(activity.bind.playerBottomSheet, messageRes, Snackbar.LENGTH_LONG)
                            .setAnchorView(activity.getSnackbarAnchor())
                            .show();
                }
            }
        });
    }

    private void initializeMediaBrowser() {
        mediaBrowserListenableFuture = new MediaBrowser.Builder(requireContext(), new SessionToken(requireContext(), new ComponentName(requireContext(), MediaService.class))).buildAsync();
    }

    private void releaseMediaBrowser() {
        MediaBrowser.releaseFuture(mediaBrowserListenableFuture);
    }

    @Override
    public void onInternetRadioStationClick(Bundle bundle) {
        serverRadioPlaybackController.cancelPending();
        MediaManager.startRadio(mediaBrowserListenableFuture, bundle.getParcelable(Constants.INTERNET_RADIO_STATION_OBJECT));
        activity.setBottomSheetInPeek(true);
    }

    @Override
    public void onInternetRadioStationLongClick(Bundle bundle) {
        RadioEditorDialog dialog = new RadioEditorDialog(new RadioCallback() {
            @Override
            public void onDismiss() {
                radioViewModel.getInternetRadioStations(getViewLifecycleOwner());
            }
        });
        dialog.setArguments(bundle);
        dialog.show(activity.getSupportFragmentManager(), null);
    }

    @Override
    public void onDismiss() {
        new Handler().postDelayed(() -> {
            if (radioViewModel != null)
                radioViewModel.refreshInternetRadioStations(getViewLifecycleOwner());
        }, 1000);
    }
}
