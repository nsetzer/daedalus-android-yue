package com.github.nicksetzer.daedalus.audio;
/*
adb shell am broadcast -a android.intent.action.MEDIA_BUTTON
adb shell input keyevent 126


run a function on the main thread of a service
Handler mainHandler = new Handler(context.getMainLooper());

Runnable myRunnable = new Runnable() {
    @Override
    public void run() {....} // This is your code
};
mainHandler.post(myRunnable);


 */
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentCallbacks2;
import android.content.Intent;
import android.content.Context;

import android.graphics.Color;

import android.media.browse.MediaBrowser;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;

import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.support.v4.media.MediaBrowserCompat;
import android.support.v4.media.MediaDescriptionCompat;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import android.text.TextUtils;
import android.view.KeyEvent;


import com.github.nicksetzer.daedalus.Log;
import com.github.nicksetzer.daedalus.R;
import com.github.nicksetzer.daedalus.audio.tasks.AudioFetchTask;
import com.github.nicksetzer.daedalus.audio.tasks.AudioSyncTask;
import com.github.nicksetzer.metallurgy.orm.dsl.DslException;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import androidx.annotation.Nullable;

import androidx.core.app.NotificationCompat;
import androidx.media.MediaBrowserServiceCompat;
import androidx.media.session.MediaButtonReceiver;
import androidx.media.utils.MediaConstants;

/**
 * Android 11 turned this from a default `Service` into a MediaBrowserServiceCompat
 * this was to support bluetooth again, under a new uniformed media api
 */
public class AudioService extends MediaBrowserServiceCompat {

    private static final String TREE_MEDIA_ROOT_ID = "/";
    private static final String TREE_MEDIA_NOW_PLAYING_ID = "/nowplaying";
    private static final String TREE_MEDIA_QUICK_LIST_ID = "/quicklist";
    private static final String TREE_MEDIA_ROOT_EMPTY_ID = "empty_root_id";


    public AudioManager m_manager;
    public Database m_database;
    Executor m_executor;

    private IBinder m_binder = new AudioBinder();

    private static class BackgroundThreadFactory implements ThreadFactory {
        private static int sTag = 1;

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable);
            thread.setName("CustomThread" + sTag);
            thread.setPriority(Process.THREAD_PRIORITY_BACKGROUND);

            // A exception handler is created to Log the exception from threads
            thread.setUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread thread, Throwable ex) {
                    android.util.Log.e("daedalus-js", thread.getName() + " encountered an error: " + ex.getMessage());
                }
            });
            return thread;
        }
    }

    private boolean m_destroyed = false;

    private boolean m_fetchRunning = false;
    private boolean m_fetchAlive = false;
    private Lock m_fetchLock;

    static final String NOTIFICATION_CHANNEL_ID = "com.github.nicksetzer.daedalus";
    NotificationManager m_notificationManager;

    public AudioService() {

        super();

        m_manager = null;

        Log.info("service construct");
    }

    @Override
    public void onCreate() {
        super.onCreate();

        Log.info("service create");

        BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
        m_executor = new ThreadPoolExecutor(
                0,
                2,
                30,
                TimeUnit.SECONDS,
                queue,
                new BackgroundThreadFactory());

        m_database = new Database(this);

        m_database.connect();
        Log.error("service create" + m_database.m_songsTable.count());

        m_fetchRunning = false;
        m_fetchLock = new ReentrantLock();


        m_manager = new AudioManager(this);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        stopSelf();
    }

    @Override
    public BrowserRoot onGetRoot(String clientPackageName, int clientUid,
                                 Bundle rootHints) {
        Log.info("service autolifecycle onGetRoot " + clientPackageName + " " + clientUid, rootHints);

        Bundle extras = new Bundle();
        extras.putInt(MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM);

        return new BrowserRoot(TREE_MEDIA_ROOT_ID, extras);
    }

    @Override
    public void onLoadChildren(final String parentMediaId,
                               final Result<List<MediaBrowserCompat.MediaItem>> result) {
        Log.info("service autolifecycle onLoadChildren:" + parentMediaId);
        //  Browsing not allowed
        if (TREE_MEDIA_ROOT_EMPTY_ID.equals(parentMediaId)) {
            result.sendResult(null);
            return;
        }

        // Check if this is the root menu:
        if (TREE_MEDIA_ROOT_ID.equals(parentMediaId)) {
            List<MediaBrowserCompat.MediaItem> mediaItems = new ArrayList<>();

            mediaItems.add(new MediaBrowserCompat.MediaItem(new MediaDescriptionCompat.Builder()
                    .setMediaId(TREE_MEDIA_NOW_PLAYING_ID)
                    .setTitle("Now Playing")
                    .build(),
                    MediaBrowserCompat.MediaItem.FLAG_BROWSABLE));

            mediaItems.add(new MediaBrowserCompat.MediaItem(new MediaDescriptionCompat.Builder()
                    .setMediaId(TREE_MEDIA_QUICK_LIST_ID)
                    .setTitle("Quick Lists")
                    .build(),
                    MediaBrowserCompat.MediaItem.FLAG_BROWSABLE));

            result.sendResult(mediaItems);

        }
        else if (TREE_MEDIA_NOW_PLAYING_ID.equals(parentMediaId)) {

            result.sendResult(m_manager.m_queue.getMediaItems(TREE_MEDIA_NOW_PLAYING_ID));

        }
        else if (TREE_MEDIA_QUICK_LIST_ID.equals(parentMediaId)) {

            List<MediaBrowserCompat.MediaItem> mediaItems = m_manager.getQuickListMediaItems();
            result.sendResult(mediaItems);

        }
        else {
            result.sendResult(null);
        }

    }

    private void startForeground() {


        String channelName = "My Background Service";
        NotificationChannel chan = new NotificationChannel(NOTIFICATION_CHANNEL_ID, channelName, NotificationManager.IMPORTANCE_NONE);
        chan.setLightColor(Color.BLUE);
        chan.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        m_notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        assert m_notificationManager != null;
        m_notificationManager.createNotificationChannel(chan);

        updateNotification();

    }

    public void updateNotification() {

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID);

        if (m_manager != null && m_manager.m_queue != null) {
            m_manager.m_queue.updateNotification(builder);
        } else {
            builder.setContentTitle("App is running in background");
        }

        // TODO: this has stopped working, manifest has the intent specified. no log indicating event is received
        builder.setDeleteIntent(MediaButtonReceiver.buildMediaButtonPendingIntent(this,
                PlaybackStateCompat.ACTION_STOP));

        builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC);

        MediaSessionCompat session = null;

        if (m_manager != null) {
            session = m_manager.getSession();
        }

        if (session != null) {

            int[] actions = {0}; // actions to show by index order added

            builder.setStyle(new androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(m_manager.getSession().getSessionToken())
                    .setShowActionsInCompactView(actions)

                    // Add a cancel button
                    .setShowCancelButton(true)
                    .setCancelButtonIntent(MediaButtonReceiver.buildMediaButtonPendingIntent(this,
                            PlaybackStateCompat.ACTION_STOP)));


        }

        Context context = getApplicationContext();
        String packageName = context.getPackageName();
        Intent openApp = context.getPackageManager().getLaunchIntentForPackage(packageName);

        openApp.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);

        // Add the Uri data so apps can identify that it was a notification click
        openApp.setAction(Intent.ACTION_VIEW);
        openApp.setData(Uri.parse("daedalus://notification.click"));

        if (m_manager != null && m_manager.m_queue != null) {

            if (session != null) {
                session.setMetadata(m_manager.m_queue.getMetadata(m_manager.m_queue.getCurrentIndex()));
                long position = m_manager.getCurrentPosition();
                int state = mediaIsPlaying() ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED;
                long updateTime = SystemClock.elapsedRealtime();
                session.setPlaybackState(new PlaybackStateCompat.Builder()
                        .setState(state, position, 1.0f, updateTime)
                        .setActions(PlaybackStateCompat.ACTION_PLAY |
                                PlaybackStateCompat.ACTION_PAUSE |
                                PlaybackStateCompat.ACTION_SEEK_TO |
                                PlaybackStateCompat.ACTION_SKIP_TO_NEXT |
                                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS |
                                PlaybackStateCompat.ACTION_PLAY_PAUSE)
                        .build());
            }




            if (mediaIsPlaying()){
                //Intent mediaIntent = new Intent(context, AudioService.class);
                //Intent mediaIntent = new Intent();
                //mediaIntent.setAction(AudioActions.ACTION_PAUSE);
                //PendingIntent pendingIntent = PendingIntent.getBroadcast(context, 0, mediaIntent, 0);

                // OLD:
                PendingIntent intent = MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PAUSE);

                builder.addAction(R.drawable.pause, "pause", intent);

                // NEW:
                //PendingIntent intent = MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PLAY_PAUSE))
                //builder.addAction(new NotificationCompat.Action(R.drawable.pause, "pause", intent);

            } else {
                //Intent mediaIntent = new Intent(context, AudioService.class);
                //Intent mediaIntent = new Intent();
                //mediaIntent.setAction(AudioActions.ACTION_PLAY);
                //PendingIntent pendingIntent = PendingIntent.getBroadcast(context, 0, mediaIntent, 0);
                PendingIntent intent = MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PLAY);
                builder.addAction(R.drawable.play, "play", intent);

            }

            {
                //Intent mediaIntent = new Intent(context, AudioService.class);
                //Intent mediaIntent = new Intent();
                //mediaIntent.setAction(AudioActions.ACTION_SKIPTOPREV);
                //PendingIntent pendingIntent = PendingIntent.getBroadcast(context, 0, mediaIntent, 0);
                PendingIntent intent = MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS);
                builder.addAction(R.drawable.previous, "previous", intent);
            }

            {
                //Intent mediaIntent = new Intent(context, AudioService.class);
                //Intent mediaIntent = new Intent();
                //mediaIntent.setAction(AudioActions.ACTION_SKIPTONEXT);
                //PendingIntent pendingIntent = PendingIntent.getBroadcast(context, 0, mediaIntent, 0);

                PendingIntent intent = MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_SKIP_TO_NEXT);
                builder.addAction(R.drawable.next, "forward", intent);

            }

            /*{
                PendingIntent intent = MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_SEEK_TO);
                builder.addAction(R.drawable.next, "forward", intent);
            }*/
        }



        Notification notification = builder.setOngoing(true)
                .setSmallIcon(R.drawable.play)
                .setPriority(NotificationManager.IMPORTANCE_HIGH)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(PendingIntent.getActivity(context, 0, openApp, PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_CANCEL_CURRENT))
                .build();

        startForeground(1, notification);

    }

    public void disableNotification() {


        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID);

        builder.setContentTitle("App is running in background");
        builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC);

        MediaSessionCompat session = null;

        Context context = getApplicationContext();
        String packageName = context.getPackageName();
        Intent openApp = context.getPackageManager().getLaunchIntentForPackage(packageName);

        openApp.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);

        // Add the Uri data so apps can identify that it was a notification click
        openApp.setAction(Intent.ACTION_VIEW);
        openApp.setData(Uri.parse("daedalus://notification.click"));

        Notification notification = builder.setOngoing(true)
                .setSmallIcon(R.drawable.play)
                .setPriority(NotificationManager.IMPORTANCE_HIGH)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(PendingIntent.getActivity(context, 0, openApp, PendingIntent.FLAG_MUTABLE|PendingIntent.FLAG_CANCEL_CURRENT))
                .build();

        startForeground(1, notification);

    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.error( "onStartCommand");
        if (m_manager != null) {
            MediaButtonReceiver.handleIntent(m_manager.getSession(), intent);
        }

        startForeground();

        if (m_manager == null) {
            m_manager = new AudioManager(this);

        }

        if (intent != null) {
            String action = intent.getAction();
            Log.info( "action intent: " + action);

            String token;
            String data;
            String url;
            int index;
            if (action != null) {
                switch (action) {
                    case AudioActions.ACTION_SET_QUEUE:
                        data = intent.getExtras().getString("data");
                        m_manager.setQueueData(data);
                        // tell android auto that the current playlist changed
                        notifyChildrenChanged(TREE_MEDIA_NOW_PLAYING_ID);
                        break;
                    case AudioActions.ACTION_UPDATE_QUEUE:
                        data = intent.getExtras().getString("data");
                        index = intent.getExtras().getInt("index");
                        m_manager.updateQueueData(index, data);
                        // tell android auto that the current playlist changed
                        notifyChildrenChanged(TREE_MEDIA_NOW_PLAYING_ID);
                        break;
                    case AudioActions.ACTION_LOAD_INDEX:
                        index = intent.getExtras().getInt("index");
                        m_manager.loadIndex(index);
                        break;
                    case AudioActions.ACTION_LOAD_URL:
                        url = intent.getExtras().getString("url");
                        if (url != null) {
                            m_manager.loadUrl(url, false, -1);
                        } else {
                            android.util.Log.e("daedalus-js", "received null url");
                        }
                        break;
                    case AudioActions.ACTION_LOAD_RADIO_URL:
                        url = intent.getExtras().getString("url");
                        if (url != null) {
                            m_manager.loadRadioUrl(url);
                        } else {
                            android.util.Log.e("daedalus-js", "received null url");
                        }
                        break;
                    case AudioActions.ACTION_PLAY_RADIO_URL:
                        url = intent.getExtras().getString("url");
                        if (url != null) {
                            m_manager.playRadioUrl(url);
                        } else {
                            android.util.Log.e("daedalus-js", "received null url");
                        }
                        break;
                    case AudioActions.ACTION_PLAY_NEXT_RADIO_URL:
                        m_manager.nextRadioTrack();
                        break;
                    case AudioActions.ACTION_PLAY:
                        Log.info("play");
                        m_manager.play();
                        break;
                    case AudioActions.ACTION_PAUSE:
                        Log.info("pause");
                        m_manager.pause();
                        break;
                    case AudioActions.ACTION_STOP:
                        Log.info("stop");
                        m_manager.stop();
                        break;
                    case AudioActions.ACTION_SKIPTONEXT:
                        Log.info("next");
                        m_manager.skipToNext();
                        break;
                    case AudioActions.ACTION_SKIPTOPREV:
                        Log.info( "prev");
                        m_manager.skipToPrev();
                        break;
                    case AudioActions.ACTION_SEEK:
                        Log.info( "prev");
                        long position = intent.getExtras().getLong("position");
                        m_manager.seek(position);
                        break;
                    case AudioActions.ACTION_FETCH:
                        Log.info( "fetch");
                        syncProgressUpdate(0, 1, "begin fetch");
                        token = intent.getExtras().getString("token");
                        launchFetchTask(token);
                        break;
                    case AudioActions.ACTION_SYNC_UPDATE:
                        Log.info("sync_update");
                        syncProgressUpdate(0, 1, "begin save");
                        String payload = intent.getExtras().getString("payload");
                        m_database.m_songsTable.updateSyncStatus(payload);
                        syncProgressUpdate(0, 1, "save complete");
                        // TODO: shouldnt this event do something
                        sendEvent(AudioEvents.ONSYNCSTATUSUPDATED, "{}");
                        break;

                    case AudioActions.ACTION_SYNC_QUERY:
                        Log.info("received sync query");
                        this.syncQuery();
                        break;
                    case AudioActions.ACTION_SYNC:
                        Log.info( "sync");
                        token = intent.getExtras().getString("token");
                        launchSyncTask(token);
                        break;
                    case AudioActions.ACTION_CANCEL_TASK:
                        Log.info("cancel task");
                        taskKill();
                    case AudioActions.ACTION_INIT_RADIO:
                        Log.info( "init radio - not implemented");
                        /*
                        token = intent.getExtras().getString("token");
                        m_manager.setToken(token);
                        token = intent.getExtras().getString("station");
                        m_manager.setStation(token);
                        */
                        break;
                    default:
                        if (action.equals("android.intent.action.MEDIA_BUTTON")) {
                            Log.info("weird action", action);
                            if (mediaIsPlaying()) {
                                m_manager.pause();
                            } else {
                                m_manager.play();
                            }
                        } else {
                            Log.error("unknown action", action);
                        }


                        break;

                }
            }
        }
        return START_NOT_STICKY;
    }



    @Override
    public void onDestroy() {

        Log.error("destroy service");

        m_destroyed = true;

        if (m_manager != null) {
            // save the resume position while the database is still open and before the
            // player is stopped
            m_manager.saveMediaPlayerState();

            if (m_manager.isPlaying()) {
                m_manager.stop();
            }

            m_manager.release();
        }

        if (m_database != null) {
            m_database.close();
        }

        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);

        if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
            Log.warn("System requesting memory trim at level " + level + ", saving state");
            if (m_manager != null && !m_manager.isPlaying()) {
                // Proactively save state during memory pressure when paused
                m_manager.saveMediaPlayerState();
            }
        }
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        Log.info("service autolifecycle onbind: ", intent.getAction());
        // check if android auto is trying to bind
        if (SERVICE_INTERFACE.equals(intent.getAction())) {
            return super.onBind(intent);
        }
        // otherwise when intent is null assume it is the main activity.
        return m_binder;
    }

    @Override
    public void onRebind(Intent intent) {
        Log.info("service rebind");
        super.onRebind(intent);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Log.info("service unbind");
        return true;
    }

    public class AudioBinder extends Binder {
        public AudioService getService() {
            return AudioService.this;
        }
    }

    /**
     * A client that bound to this service can still hold a reference to it after the
     * service was destroyed: onServiceDisconnected() is only called when the connection
     * dies unexpectedly, not for an ordinary stop. The player and the database are gone
     * at that point, so every caller that kept a reference has to check this first.
     *
     * @return false once the service has been destroyed
     */
    public boolean isAlive() {
        return !m_destroyed && m_manager != null && m_manager.isAlive();
    }

    public boolean mediaIsPlaying() {
        if (m_manager == null) {
            return false;
        }
        return m_manager.isPlaying();
    }

    public String mediaQueueData() {
        if (m_manager == null) {
            return "[]";
        }
        return m_manager.getQueueData();
    }

    public String getFormattedTimeUpdate() {
        if (m_manager == null) {
            return "{}";
        }
        return m_manager.formatTimeUpdate();
    }

    public int getCurrentIndex() {
        if (m_manager == null) {
            return 0;
        }
        return m_manager.m_queue.getCurrentIndex();
    }

    public void sendEvent(String name, String payload) {

        Intent intent = new Intent();
        intent.setAction(AudioActions.ACTION_EVENT);
        intent.putExtra( "name", name);
        intent.putExtra( "payload", payload);
        //Log.info("sending event: " + name);
        sendBroadcast(intent);
    }

    public void launchFetchTask(String token) {

        m_fetchLock.lock();
        try {
            if (!m_fetchRunning) {
                m_fetchRunning = true;
                m_fetchAlive = true;
                m_executor.execute(new AudioFetchTask(this, token));

            }
        } finally {
            m_fetchLock.unlock();
        }
    }

    public void syncQuery() {
        m_fetchLock.lock();
        try {
            if (!m_fetchRunning) {
                sendEvent(AudioEvents.ONSYNCCOMPLETE, "{}");
            }
        } finally {
            m_fetchLock.unlock();
        }
    }

    public void taskKill() {
        m_fetchLock.lock();
        try {
            if (m_fetchRunning) {
                m_fetchAlive = false;
            }
        } finally {
            m_fetchLock.unlock();
        }
    }

    public boolean taskIsKill() {
        boolean kill;
        m_fetchLock.lock();
        try {
            kill = !m_fetchAlive;
        } finally {
            m_fetchLock.unlock();
        }
        return kill;
    }

    public void fetchProgressUpdate(int count, int total) {
        sendEvent(AudioEvents.ONFETCHPROGRESS, "{\"count\": " + count + ", \"total\": " + total + "}");
    }

    public void fetchComplete() {
        m_fetchLock.lock();
        try {
            m_fetchRunning = false;
            sendEvent(AudioEvents.ONFETCHCOMPLETE, "{}");
        } finally {
            m_fetchLock.unlock();
        }
    }

    public void launchSyncTask(String token) {

        m_fetchLock.lock();
        try {
            if (!m_fetchRunning) {
                m_fetchRunning = true;
                m_fetchAlive = true;
                m_executor.execute(new AudioSyncTask(this, token));
            }
        } finally {
            m_fetchLock.unlock();
        }
    }

    public void syncProgressUpdate(int index, int total, String message) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("index", index);
            obj.put("total", total);
            obj.put("message", message);

            sendEvent(AudioEvents.ONSYNCPROGRESS, obj.toString());
        } catch (JSONException e) {
            Log.error("failed to update sync progress", e);
        }

    }

    public void syncComplete() {
        m_fetchLock.lock();
        try {
            m_fetchRunning = false;
            sendEvent(AudioEvents.ONSYNCCOMPLETE, "{}");
        } finally {
            m_fetchLock.unlock();
        }
    }

    public String mediaBuildForest(String query, int syncState, int showBannished) {

        try {
            return m_database.m_songsTable.queryForest(query, syncState, showBannished).toString();
        } catch (DslException e) {
            Log.error("dsl error", e);
            JSONObject obj = new JSONObject();
            try {
                obj.put("title", "Query Error");
                String msg = e.getMessage();
                msg = msg.replace('\"', '\'');
                obj.put("message", msg);


                Log.info(obj.toString());
                sendEvent(AudioEvents.ONEXCEPT, obj.toString());
            } catch (JSONException ex2) {
                Log.error("error formatting exception", ex2);
            }
        }
        return "";

    }

    public JSONArray querySongs(String query) {
        try {
            return m_database.m_songsTable.query(query, 1, 0);
        } catch (DslException e) {
            return new JSONArray();
        }
    }
    public String getSyncInfo() {

        JSONObject obj = new JSONObject();

        long synced = m_database.m_songsTable.getSyncedCount();
        long count = m_database.m_songsTable.count();

        try {
            obj.put("record_count", count);
            obj.put("synced_tracks", synced);
        } catch (JSONException e) {
            Log.error("format error", e);
        }

        return obj.toString();
    }

}
