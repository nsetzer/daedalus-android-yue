package com.github.nicksetzer.daedalus.audio;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioFocusRequest;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.support.v4.media.MediaBrowserCompat;
import android.support.v4.media.MediaDescriptionCompat;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

import androidx.annotation.NonNull;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.FileDataSource;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ogg.OggExtractor;

import com.github.nicksetzer.daedalus.Log;
import com.github.nicksetzer.daedalus.audio.tasks.RadioNextTrackTask;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringWriter;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/*
TODO: update the media session queue.
    every time a new song is loaded update the queue with the next few tracks.

        MediaDescription desc = new MediaDescription.Builder().setTitle()
        MediaSession.QueueItem item = new MediaSession.QueueItem(desc));

 */
public class AudioManager {

    private final AudioService m_service;

    //final String MP3URL = "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3";

    private final BTReceiver m_receiver;

    private final MediaSessionCompat m_session;

    private ExoPlayer m_mediaPlayer;

    private final android.media.AudioManager m_manager;
    private AudioFocusRequest m_audioFocusRequest;

    private boolean m_autoPlay = true;
    private int m_playback_mode = 0;

    private String m_token = null;
    private String m_station = null;

    private String m_currentUrl = null;
    private long m_pausedTimeMs = -1;

    AudioQueue m_queue;

    private boolean m_isPlaying = false;

    // set when playback was paused because another app took audio focus temporarily.
    // playback is only resumed automatically on AUDIOFOCUS_GAIN when this is set,
    // otherwise an unrelated focus change can start playing music out of the blue.
    private boolean m_pausedByTransientFocusLoss = false;

    private boolean m_released = false;

    PlayerEventListener m_mediaListener;

    public AudioManager(AudioService service) {

        m_service = service;

        m_queue = new AudioQueue();

        Context context = service.getApplicationContext();

        // adb shell input keyevent <keycode>
        // keycode: 126: play, 85: pause
        // https://developer.android.com/reference/android/view/KeyEvent.html
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_MEDIA_BUTTON);

        m_receiver = new BTReceiver();
        context.registerReceiver(m_receiver, filter, Context.RECEIVER_NOT_EXPORTED);

        m_session = new MediaSessionCompat(context, "AudioService");

        PlaybackStateCompat state = new PlaybackStateCompat.Builder()
                .setActions(
                        PlaybackStateCompat.ACTION_PLAY |
                        PlaybackStateCompat.ACTION_PAUSE |
                        PlaybackStateCompat.ACTION_SEEK_TO |
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT |
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS |
                        PlaybackStateCompat.ACTION_PLAY_PAUSE).build();

        m_session.setPlaybackState(state);
        m_session.setCallback(new BTCallback(this));
        m_session.setActive(true);
        m_service.setSessionToken(m_session.getSessionToken());

        m_mediaPlayer = new ExoPlayer.Builder(m_service)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build();

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .setUsage(C.USAGE_MEDIA)
                .build();
        // Set handleAudioFocus to false because we manage it manually
        m_mediaPlayer.setAudioAttributes(attrs, false);
        m_mediaPlayer.setHandleAudioBecomingNoisy(true);

        m_mediaListener = new PlayerEventListener(this);
        m_mediaPlayer.addListener(m_mediaListener);

        m_manager = (android.media.AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        m_manager.setMode(android.media.AudioManager.MODE_NORMAL);

        // Initialize audio focus request
        android.media.AudioAttributes focusAttrs = new android.media.AudioAttributes.Builder()
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .build();

        m_audioFocusRequest = new AudioFocusRequest.Builder(
                android.media.AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(focusAttrs)
                .setOnAudioFocusChangeListener(this::onAudioFocusChange)
                .setWillPauseWhenDucked(true)
                .build();

        loadQueueData();

        loadMediaPlayerState();

        initQuickList();

        Log.info("media session created");
    }

    public String formatTimeUpdate() {
        JSONObject update = new JSONObject();

        if (m_mediaPlayer == null) {
            // the player has been released, report a neutral position
            try {
                update.put("duration", 0);
                update.put("position", 0);
                update.put("currentIndex", m_queue.getCurrentIndex());
            } catch (JSONException e) {
                android.util.Log.e("daedalus-js", "failed to format json");
            }
            return update.toString();
        }

        // position is the time in milliseconds
        long duration = m_mediaPlayer.getDuration();
        // duration is -1 during streaming
        if (duration < 0) {
            duration = 0;
        }
        try {
            update.put("duration", duration);
            update.put("position", m_mediaPlayer.getCurrentPosition());
            update.put("currentIndex", m_queue.getCurrentIndex());
        } catch (JSONException e) {
            android.util.Log.e("daedalus-js", "failed to format json");
        }
        return update.toString();
    }

    /**
     * @return false once release() has been called, after which the player and the
     *         owning service can no longer be used.
     */
    public boolean isAlive() {
        return !m_released && m_mediaPlayer != null;
    }

    public MediaSessionCompat getSession() {
        return m_session;
    }

    //public MediaPlayer getPlayer() { return m_mediaPlayer; }

    public long getCurrentPosition() {
        if (m_mediaPlayer == null) {
            return 0;
        }
        return m_mediaPlayer.getCurrentPosition();
    }

    public void setQueueData(final String data) {

        m_queue.setData(data);

        if (m_queue.length() > 0) {
            m_queue.setCurrentIndex(0);
        } else {
            m_queue.setCurrentIndex(-1);
        }

        saveQueueData(data, m_queue.getCurrentIndex());


    }

    public String getQueueData() {
        return m_queue.getData();
    }

    public void updateQueueData(int index, final String data) {
        // update the queue to contain the new sequence of tracks
        // if index >=0 then update the current index to index
        //
        m_queue.setData(data);

        if (m_queue.length() > 0) {
            if (index >= 0 && m_queue.getCurrentIndex() != index) {
                m_queue.setCurrentIndex(index);
            }
        } else {
            m_queue.setCurrentIndex(-1);
        }

        saveQueueData(data, m_queue.getCurrentIndex());
    }

    /**
     *
     * @param url path to resource local file or url
     * @param autoPlay begin playback when finished loading
     * @param initialTimeMs -1: play from beginning, >=0 begin playback from time T in MS
     */
    public void loadUrl(final String url, boolean autoPlay, long initialTimeMs) {
        m_currentUrl = null;
        m_autoPlay = autoPlay;
        m_pausedTimeMs = initialTimeMs;

        if (url == null) {
            android.util.Log.e("daedalus-js", "null url given");
            return;
        }

        if (m_mediaPlayer == null) {
            Log.warn("mediaplayer load: player has been released");
            return;
        }

        if (m_mediaPlayer.isPlaying()) {
            m_mediaPlayer.stop();
        }

        Uri uri;
        if (url.startsWith("/storage")) {
            // support local files with '#' and other special uri characters
            uri = Uri.fromFile(new File(url));
        } else {
            uri = Uri.parse(url);
        }

        MediaItem item = new MediaItem.Builder()
                .setMediaId(url)
                .setUri(uri).build();

        m_mediaPlayer.setMediaItem(item);
        m_mediaPlayer.setPlayWhenReady(m_autoPlay);
        m_mediaPlayer.prepare();

        m_currentUrl = url;
    }

    @Deprecated
    public void loadUrl(final String url) {
        m_currentUrl = null;
        m_pausedTimeMs = -1;

        if (url == null) {
            android.util.Log.e("daedalus-js", "null url given");
            return;
        }

        if (m_mediaPlayer == null) {
            Log.warn("mediaplayer load: player has been released");
            return;
        }

        if (m_mediaPlayer.isPlaying()) {
            m_mediaPlayer.stop();
        }


        Uri uri;
        if (url.startsWith("/storage")) {
            // support local files with '#' and other special uri characters
            uri = Uri.fromFile(new File(url));
        } else {
            uri = Uri.parse(url);
        }

        MediaItem item = new MediaItem.Builder()
                .setMediaId(url)
                .setMimeType(MimeTypes.AUDIO_OGG)
                .setUri(uri).build();

        m_mediaPlayer.setMediaItem(item);
        m_mediaPlayer.prepare();
        m_currentUrl = url;
    }

    public void loadRadioUrl(final String url) {
        m_playback_mode = 1;
        loadUrl(url, false, -1);

        // replace the existing meta data with dummy data if there was an error
        MediaMetadataCompat data = new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "Unknown Artist")
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "Unknown Album")
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, "Unknown Title")
                .build();

        m_session.setMetadata(data);
    }

    public void playRadioUrl(final String url) {
        m_playback_mode = 1;
        loadUrl(url, true, -1);

        // replace the existing meta data with dummy data if there was an error
        MediaMetadataCompat data = new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "Unknown Artist")
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "Unknown Album")
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, "Unknown Title")
                .build();

        m_session.setMetadata(data);
    }

    public void loadIndex(int index) {
        m_queue.setCurrentIndex(index);
        SettingsTable tab = m_service.m_database.m_settingsTable;
        tab.setInt("current_index", index);
        m_playback_mode = 0;
        loadUrl( m_queue.getUrl(index), true, -1);

        // get the current meta data
        MediaMetadataCompat data = m_queue.getMetadata(index);

        if (data == null) {
            // replace the existing meta data with dummy data if there was an error
            data = new MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "Unknown Artist")
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "Unknown Album")
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, "Unknown Title")
                    .build();
        }

        m_session.setMetadata(data);

        m_service.updateNotification();

        updateProgressBar();
        m_service.sendEvent("onindexchanged", "{\"index\": " + m_queue.getCurrentIndex() + "}");
    }

    public void play() {

        if (m_mediaPlayer == null) {
            Log.warn("mediaplayer play: player has been released");
            return;
        }

        /*
            playback can fail with an error (-32, 0) if the media has been paused
            for a long time. Android may clean up resources during extended pause periods.
            We now validate ExoPlayer state and request audio focus to prevent this.
         */

        // Request audio focus before attempting playback
        if (!requestAudioFocus()) {
            Log.warn("Failed to obtain audio focus, cannot play");
            return;
        }

        if (m_currentUrl == null) {
            Log.warn("mediaplayer play: no current url");
            return;
        }

        // Check if ExoPlayer is in IDLE state (media was released)
        int state = m_mediaPlayer.getPlaybackState();
        boolean willPlay = m_mediaPlayer.getPlayWhenReady();
        Log.info("mediaplayer state before play: " + state + ", playWhenReady: " + willPlay);

        if (state == Player.STATE_IDLE) {
            // Player was released during pause, reload the media
            Log.warn("Player in IDLE state, reloading media from: " + m_currentUrl);
            int currentIndex = m_queue.getCurrentIndex();
            long resumeTime = m_pausedTimeMs >= 0 ? m_pausedTimeMs : m_mediaPlayer.getCurrentPosition();
            m_pausedByTransientFocusLoss = false;
            loadUrl(m_queue.getUrl(currentIndex), true, resumeTime);
            return; // loadUrl will handle autoplay
        }

        Log.info("mediaplayer play");

        // Seek to saved position before playing if we have one.
        // the saved position is only meaningful until playback resumes: clear it so a
        // later play() can not rewind to a position from a much earlier pause.
        if (m_pausedTimeMs >= 0) {
            m_mediaPlayer.seekTo(m_pausedTimeMs);
            Log.info("seeked to paused position: " + m_pausedTimeMs);
            m_pausedTimeMs = -1;
        }

        m_pausedByTransientFocusLoss = false;

        m_mediaPlayer.play();
        Log.info("called m_mediaPlayer.play(), isPlaying: " + m_mediaPlayer.isPlaying());

        long ct = getCurrentPosition();
        Log.info("on play current_time=" + ct + " paused_time=" + m_pausedTimeMs);

        m_service.updateNotification();

        updateProgressBar();
        sendStatus();
    }

    public void sendStatus() {
        boolean playing = m_mediaPlayer != null && m_mediaPlayer.isPlaying();
        String event = (playing?AudioEvents.ONPLAY:AudioEvents.ONERROR);
        m_service.sendEvent(event, "{}");
    }

    /**
     * Pause playback on request: from the user, from a bluetooth device or because the
     * audio output went away. Audio focus is released and playback will not resume by
     * itself.
     */
    public void pause() {
        m_pausedByTransientFocusLoss = false;
        pauseInternal(true);
    }

    /**
     * @param abandonFocus release audio focus. Must be false when pausing because of a
     *                     transient focus loss, otherwise the system never hands focus
     *                     back and playback can not be resumed afterwards.
     */
    private void pauseInternal(boolean abandonFocus) {
        Log.info("mediaplayer pause (abandon focus: " + abandonFocus + ")");
        //android.util.Log.d("myapp", android.util.Log.getStackTraceString(new Exception()));

        if (m_mediaPlayer == null) {
            Log.warn("mediaplayer pause: player has been released");
            return;
        }

        m_mediaPlayer.pause();

        if (abandonFocus) {
            abandonAudioFocus();
        }

        m_pausedTimeMs = getCurrentPosition();

        m_service.updateNotification();

        updateProgressBar();
        String event = (m_mediaPlayer.isPlaying()?AudioEvents.ONERROR:AudioEvents.ONPAUSE);
        m_service.sendEvent(event, "{}");

        saveMediaPlayerState();
    }

    public void stop() {
        m_pausedByTransientFocusLoss = false;

        if (m_mediaPlayer == null) {
            Log.warn("mediaplayer stop: player has been released");
            return;
        }

        m_mediaPlayer.stop();

        abandonAudioFocus();
    }

    public void release() {

        m_released = true;

        try {
            Log.info("service release");

            m_exoHandler.removeCallbacks(updateProgressAction);

            if (m_mediaPlayer != null) {
                if (m_mediaPlayer.isPlaying()) {
                    m_mediaPlayer.stop();
                }

                m_mediaPlayer.removeListener(m_mediaListener);
                m_mediaPlayer.release();

                m_mediaPlayer = null;
            }

            abandonAudioFocus();

            // the media session outlives the service unless it is released here: a live
            // session keeps routing media buttons (a car sending play on reconnect) into
            // this manager, whose player is now gone.
            m_session.setCallback(null);
            m_session.setActive(false);
            m_session.release();

            try {
                m_service.getApplicationContext().unregisterReceiver(m_receiver);
            } catch (IllegalArgumentException e) {
                Log.warn("media button receiver was not registered");
            }
        } catch (RuntimeException e) {
            Log.error("failed to release", e.getMessage());
        }
    }

    public void nextRadioTrack() {

        m_service.m_executor.execute(new RadioNextTrackTask(m_service, m_token, m_station));

    }

    public void onSongEnd() {

        if (m_playback_mode == 0) {
            // normal playback
            try {
                long spk = m_queue.getSpk(m_queue.getCurrentIndex());
                m_service.m_database.m_songsTable.updatePlayTime(spk);
            } catch (JSONException e) {
                android.util.Log.e("daedalus-js", "unable update song playtime");
            }
            skipToNext();
        } else {
            // radio playback
            nextRadioTrack();
        }
    }

    public void skipToNext() {
        if (m_queue.next()) {
            loadIndex(m_queue.getCurrentIndex());
            m_service.sendEvent("onindexchanged", "{\"index\": " + m_queue.getCurrentIndex() + "}");
        } else {
            m_service.disableNotification();
        }

    }

    public void skipToPrev() {
        if (m_queue.prev()) {
            loadIndex(m_queue.getCurrentIndex());
            m_service.sendEvent("onindexchanged", "{\"index\": " + m_queue.getCurrentIndex() + "}");
        }
    }

    public void seek(long pos) {
        // seek to a position, units: ms
        Log.info("seek to " + pos);
        android.util.Log.d("myapp", android.util.Log.getStackTraceString(new Exception()));
        if (!m_isPlaying) {
            m_pausedTimeMs = pos;
        }

        if (m_mediaPlayer == null) {
            Log.warn("mediaplayer seek: player has been released");
            return;
        }

        m_mediaPlayer.seekTo(pos);
        m_service.updateNotification();
    }

    public boolean isPlaying() {
        return m_isPlaying;
    }

    public void setToken(final String token) {
        m_token = token;
    }

    public void setStation(final String station) {
        m_station = station;
    }

    public void saveQueueData(String data, int index) {
        // save the queue to a text file using json format
        String path = m_service.getExternalFilesDir(null)+ "/" + "queue.json";
        FileOutputStream stream = null;
        try {

            android.util.Log.e("daedalus-js", "write queue path is: '" + path + "'");
            android.util.Log.e("daedalus-js", "writing " + data.length() + " bytes.");

            File file = new File(path);
            stream = new FileOutputStream(file, false);

            stream.write(data.getBytes());
            stream.flush();

            android.util.Log.e("daedalus-js", "saved queue data: " +  m_queue.length());
        }
        catch (IOException|RuntimeException e) {
            android.util.Log.e("Exception", "File write failed: " + e);
        }
        finally {
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException e) {
                    android.util.Log.e("daedalus-js", "File close failed: " + e);
                }
            }
        }
    }

    public void loadQueueData() {
        String path = m_service.getExternalFilesDir(null)+ "/" + "queue.json";
        FileInputStream stream = null;
        try {

            File f = new File(path);
            if (!f.exists()) {
                android.util.Log.e("daedalus-js", "queue data does not exist");
                return;
            }

            android.util.Log.e("daedalus-js", "load queue path is: '" + path + "'");
            stream = new FileInputStream(path);

            InputStreamReader streamReader = new InputStreamReader(stream);
            BufferedReader reader = new BufferedReader(streamReader);

            StringWriter writer = new StringWriter();
            String line = reader.readLine();

            while (line != null && !line.equals("")) {
                writer.write(line);
                line = reader.readLine();
            }

            String data = writer.toString();
            android.util.Log.e("daedalus-js", "read " + data.length() + " bytes.");
            m_queue.setData(data);

            android.util.Log.e("daedalus-js", "loaded queue data: " + m_queue.length());
        } catch (IOException|RuntimeException e) {
            android.util.Log.e("daedalus-js", "File read failed: " + e);
        }
        finally {
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException e) {
                    android.util.Log.e("daedalus-js", "File close failed: " + e);
                }
            }
        }
    }

    private void loadMediaPlayerState() {
        SettingsTable tab = m_service.m_database.m_settingsTable;
        int current_index;
        long current_time;

        long count = tab.count();

        try {
            current_index = tab.getInt("current_index");
        } catch (SettingsTable.MissingValue e) {
            current_index = -1;
        }

        try {
            current_time = tab.getLong("current_time");
        } catch (SettingsTable.MissingValue e) {
            current_time = -1;
        }

        Log.info("load state: count=" + count + " index=" + current_index + " time_ms=" + current_time);

        if (current_index >= 0 && current_index < m_queue.length()) {
            m_queue.setCurrentIndex(current_index);
            loadUrl(m_queue.getUrl(current_index), false, current_time);
        }
    }

    private void _arraySwap(JSONArray array, int i, int j) throws JSONException {
        Object a = array.get(i);
        Object b = array.get(j);
        array.put(j, a);
        array.put(i, b);
    }

    private void _shuffle(JSONArray array) {
        Random rand = new Random();
        try {
            int end = array.length();
            while (end-- > 1) {
                int idx = rand.nextInt(end);
                _arraySwap(array, idx, end);
            }
        } catch (JSONException e) {
            Log.error(e.getMessage());
        }
    }

    public class QuickItem {
        public String m_desc;
        public String m_query;

        public QuickItem(String desc, String query) {
            m_desc = desc;
            m_query = query;
        }

        public String getDesc() {
            return m_desc;
        }

        public String getQuery() {
            return m_query;
        }
    }

    private List<QuickItem> m_quicklist;

    private void initQuickList() {
        m_quicklist = new ArrayList<>();

        m_quicklist.add(new QuickItem("Driving Hits Volume 1", "comment=\":DRV\" && p lt -14d"));
        m_quicklist.add(new QuickItem("Driving Hits Volume 2", "comment=\":VL2\" && p lt -14d"));
        m_quicklist.add(new QuickItem("Driving Hits Volume 3", "(comment=\":DRV\" || comment=\":VL2\") && p lt -14d"));
        m_quicklist.add(new QuickItem("Best Albums", "comment=\":BEST\" && p lt -14d"));
        m_quicklist.add(new QuickItem("STP Radio", "\"stone temple pilots\" not STPLIGHT && p lt -14d"));
        m_quicklist.add(new QuickItem("Mark Lanegan Radio", "lanegan && rte gt 3 && p lt -14d"));
        m_quicklist.add(new QuickItem("Soundwitch Radio", "soundwitch"));
        m_quicklist.add(new QuickItem("Gothic Emily", "\"gothic emily\""));



    }

    List<MediaBrowserCompat.MediaItem> getQuickListMediaItems() {

        List<MediaBrowserCompat.MediaItem> mediaItems = new ArrayList<>();

        int idx = 0;
        for (QuickItem item : m_quicklist) {
            mediaItems.add(new MediaBrowserCompat.MediaItem(new MediaDescriptionCompat.Builder()
                    .setMediaId("/quicklist/" + idx)
                    .setTitle(item.getDesc())
                    .build(),
                    MediaBrowserCompat.MediaItem.FLAG_PLAYABLE));
            idx += 1;
        }

        return mediaItems;
    }


    public void buildQuickList(int index) {

        if (index < 0 || index >= m_quicklist.size()) {
            return;
        }

        String query = m_quicklist.get(index).getQuery();

        JSONArray tracks = m_service.querySongs(query);

        Log.info("found tracks: " + tracks.length());

        if (tracks.length()==0) {
            return;
        }

        _shuffle(tracks);

        while (tracks.length() > 200) {
            tracks.remove(tracks.length()-1);
        }

        // TODO: client expects id, not uid
        for (int i=0; i < tracks.length(); i++) {
            try {
                JSONObject track = (JSONObject) tracks.get(i);
                track.put("id", track.get("uid"));
            } catch (JSONException e) {
                Log.error("unable to update track id");
            }
        }

        String data = tracks.toString();

        this.setQueueData(data);

        this.loadIndex(0);

        m_service.notifyChildrenChanged("/nowplaying");

        Log.info("oninvalidateplaylist");
        m_service.sendEvent("oninvalidateplaylist", "{}");
    }

    /**
     * Request audio focus from the system.
     * @return true if audio focus was granted, false otherwise
     */
    private boolean requestAudioFocus() {
        if (m_manager == null || m_audioFocusRequest == null) {
            Log.warn("Cannot request audio focus: manager or request is null");
            return false;
        }
        int result = m_manager.requestAudioFocus(m_audioFocusRequest);
        boolean granted = result == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        Log.info("Audio focus request: " + (granted ? "GRANTED" : "DENIED"));
        return granted;
    }

    /**
     * Abandon audio focus when pausing or stopping playback.
     */
    private void abandonAudioFocus() {
        if (m_manager == null || m_audioFocusRequest == null) {
            Log.warn("Cannot abandon audio focus: manager or request is null");
            return;
        }
        int result = m_manager.abandonAudioFocusRequest(m_audioFocusRequest);
        Log.info("Audio focus abandoned: " + (result == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED ? "SUCCESS" : "FAILED"));
    }

    /**
     * Handle audio focus changes from the system.
     * @param focusChange the type of focus change
     */
    private void onAudioFocusChange(int focusChange) {
        if (m_mediaPlayer == null) {
            Log.warn("onAudioFocusChange called but mediaPlayer is null, ignoring");
            return;
        }

        switch (focusChange) {
            case android.media.AudioManager.AUDIOFOCUS_GAIN:
                // Regained focus, restore volume if ducked
                Log.info("Audio focus GAIN, paused by transient loss: " + m_pausedByTransientFocusLoss);
                m_mediaPlayer.setVolume(1.0f);
                // Only resume when *we* paused for a transient focus loss. Resuming on
                // any focus gain makes playback start on its own long after the user
                // stopped it, for instance when an unrelated app gives focus back.
                if (m_pausedByTransientFocusLoss) {
                    m_pausedByTransientFocusLoss = false;
                    if (!m_isPlaying && m_currentUrl != null) {
                        play();
                    }
                }
                break;

            case android.media.AudioManager.AUDIOFOCUS_LOSS:
                // Permanent loss of audio focus, pause and save state
                Log.info("Audio focus LOSS (permanent)");
                m_pausedByTransientFocusLoss = false;
                if (m_isPlaying) {
                    pauseInternal(true);
                }
                break;

            case android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                // Temporary loss (e.g. phone call), pause playback. Audio focus is kept
                // so that the system hands it back when the interruption is over.
                Log.info("Audio focus LOSS_TRANSIENT");
                if (m_isPlaying) {
                    m_pausedByTransientFocusLoss = true;
                    pauseInternal(false);
                }
                break;

            case android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                // Temporary loss but can duck (lower volume)
                Log.info("Audio focus LOSS_TRANSIENT_CAN_DUCK");
                m_mediaPlayer.setVolume(0.3f);
                break;

            default:
                Log.warn("Unknown audio focus change: " + focusChange);
                break;
        }
    }

    void saveMediaPlayerState() {

        if (m_service == null || m_service.m_database == null) {
            Log.warn("unable to save media player state: service or database is null");
            return;
        }

        if (m_service.m_database.isClosed()) {
            Log.warn("unable to save media player state because DB is closed");
            return;
        }
        int index = m_queue.getCurrentIndex();
        // m_pausedTimeMs is cleared once playback resumes, fall back to the live
        // position so state saved while playing still restores where we left off
        long time = m_pausedTimeMs >= 0 ? m_pausedTimeMs : getCurrentPosition();
        Log.info("save state: index=" + index + " time_ms=" + time);
        SettingsTable tab = m_service.m_database.m_settingsTable;
        //tab.delete_all_rows();
        tab.setInt("current_index", index);
        tab.setLong("current_time", time);


    }

    static class PlayerEventListener implements Player.Listener {

        private final AudioManager m_manager;
        PlayerEventListener(AudioManager manager) {
            m_manager = manager;
        }

        private String stateName(int state) {
            switch (state){
                case Player.STATE_IDLE:
                    return "IDLE";
                case Player.STATE_BUFFERING:
                    return "BUFFERING";
                case Player.STATE_READY:
                    return "READY";
                case Player.STATE_ENDED:
                    return "ENDED";
                default:
                    return "UNKNOWN";
            }
        }

        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {

            if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) {
                // ExoPlayer pauses itself when the audio output disappears (bluetooth
                // disconnecting when leaving the car, headphones unplugged). Run the same
                // bookkeeping as an explicit pause, otherwise audio focus is never
                // released and the resume position is never saved.
                Log.info("audio became noisy, pausing playback");
                m_manager.pause();
            }
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            m_manager.m_isPlaying = isPlaying;
            m_manager.updateProgressBar();
        }

        @Override
        public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {

            Log.warn("player discontinuity " + reason + " : " + oldPosition.positionMs + " => " + newPosition.positionMs);
        }

        @Override
        public void onPlaybackStateChanged(int playbackState) {
            Log.warn("player state changed. state: " + playbackState + " " + stateName(playbackState));

            if (playbackState == Player.STATE_IDLE && m_manager != null && m_manager.m_currentUrl != null) {
                Log.info("ExoPlayer entered IDLE with media loaded - possible resource cleanup");
            }

            switch (playbackState) {

                case Player.STATE_ENDED:
                    m_manager.onSongEnd();
                    break;

                case Player.STATE_IDLE:
                case Player.STATE_BUFFERING:
                case Player.STATE_READY:
                default:
                    m_manager.updateProgressBar();
                    break;
            }
        }

        // implementing this prevents onPlayerError from being handled
//        @Override
//        public void onEvents(@NonNull Player player, Player.Events events) {
//            //Player.Listener.super.onEvents(player, events);
//            Log.error("lifecycle playback event: " + events.toString());
//
//
//        }

        public static long getFileSize(String filePath) {
            File file = new File(filePath);
            if (file.equals(null)) {
                return -2;
            }
            if (file.exists() && file.isFile()) {
                return file.length();
            } else {
                return -1;
            }
        }

//        public static boolean isOggFile(String filePath) {
//            File file = new File(filePath);
//
//            if (!file.exists() || !file.isFile()) {
//                System.out.println("File does not exist or is not a valid file: " + filePath);
//                return false;
//            }
//
//            DataSource dataSource = new FileDataSource();
//            DataSpec dataSpec = new DataSpec(Uri.fromFile(file));
//
//            try {
//                dataSource.open(dataSpec);
//                ExtractorInput extractorInput = new DefaultExtractorInput(
//                        dataSource, 0, file.length()
//                );
//
//                OggExtractor oggExtractor = new OggExtractor();
//                return oggExtractor.sniff(extractorInput);
//            } catch (IOException e) {
//                System.out.println("Error reading file: " + e.getMessage());
//                return false;
//            } finally {
//                try {
//                    dataSource.close();
//                } catch (IOException ignored) {
//                }
//            }
//        }

        @Override
        public void onPlayerError(PlaybackException error) {
            String name = PlaybackException.getErrorCodeName(error.errorCode);
            int index = m_manager.m_queue.getCurrentIndex();
            try {
                long spk = m_manager.m_queue.getSpk(index);
                String path = m_manager.m_service.m_database.m_songsTable.getFilePath(spk);
                Log.error(path + " : size = " + getFileSize(path) );

            } catch (JSONException e) {
                Log.error("unable update song playtime");
            }


            String url = m_manager.m_queue.getUrl(index);

            StringBuilder sb = new StringBuilder();
            sb.append("lifecycle playback error: ");
            sb.append(name);
            sb.append(" : ");
            sb.append(error.getMessage());
            sb.append(" : ");
            sb.append(index);
            sb.append(" : ");
            sb.append(url);

            Log.error(sb.toString());
            //Player.Listener.super.onPlayerError(error);
            //onSongEnd();
        }



    }

    private final Handler m_exoHandler = new Handler(Looper.getMainLooper());
    private final Runnable updateProgressAction = this::updateProgressBar;
    private void updateProgressBar() {


        // updating the notification here breaks seeing in android auto
        // only the session state needs to be updated
        // the notification and android auto progress will be updated.

        if (m_mediaPlayer == null) {
            return;
        }

        long position = m_mediaPlayer.getCurrentPosition();
        int state = m_isPlaying ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED;
        long updateTime = SystemClock.elapsedRealtime();
        m_session.setPlaybackState(new PlaybackStateCompat.Builder()
                .setState(state, position, 1.0f, updateTime)
                .setActions(PlaybackStateCompat.ACTION_PLAY |
                        PlaybackStateCompat.ACTION_PAUSE |
                        PlaybackStateCompat.ACTION_SEEK_TO |
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT |
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS |
                        PlaybackStateCompat.ACTION_PLAY_PAUSE)
                .build());

        m_exoHandler.removeCallbacks(updateProgressAction);

        int playbackState = m_mediaPlayer.getPlaybackState();

        // only keep the ticker alive while playback is actually progressing. the state
        // pushed above is enough while paused, and a one second timer would otherwise
        // keep running for as long as the service lives.
        boolean progressing = m_mediaPlayer.getPlayWhenReady()
                && (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING);

        if (!progressing) {
            return;
        }

        long delayMS=1000;
        if (playbackState == Player.STATE_READY) {
            long delta = 1000 - m_mediaPlayer.getCurrentPosition() % 1000;
            if (delta < 200) {
                delta = 200;
            }
            delayMS = delta;
        }

        m_exoHandler.postDelayed(updateProgressAction, delayMS);

    }
}
