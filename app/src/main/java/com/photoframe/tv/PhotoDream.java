package com.photoframe.tv;

import android.os.Handler;
import android.os.Looper;
import android.service.dreams.DreamService;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

/**
 * Screensaver version. Interactive: remote keys go to the page (Left/Right = previous/next photo,
 * OK = pause/settings). Back leaves; the Home button also leaves.
 */
public class PhotoDream extends DreamService {
    private WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** Lets the page call AndroidApp.* methods */
    public class Bridge {
        @JavascriptInterface
        public void exit() {
            ui.post(PhotoDream.this::finish);
        }

        @JavascriptInterface
        public void media(String which) {
            Web.mediaKey(PhotoDream.this, which);
        }

        @JavascriptInterface
        public void audioFocus(boolean gain) {
            Web.setAudioFocus(PhotoDream.this, gain);
        }

        @JavascriptInterface
        public int getVolume() {
            return Web.getMusicVolume(PhotoDream.this);
        }

        @JavascriptInterface
        public void setVolume(int percent) {
            Web.setMusicVolume(PhotoDream.this, percent);
        }

        @JavascriptInterface
        public void syncMusic(int tv, String stateJson) {
            MusicService.syncFromBridge(PhotoDream.this, tv, stateJson);
        }

        @JavascriptInterface
        public void stopMusic() {
            MusicService.stopService(PhotoDream.this);
        }

        @JavascriptInterface
        public boolean isMusicPlaying() {
            return MusicService.isPlayingNow();
        }

        @JavascriptInterface
        public long getMusicPositionMs() {
            return MusicService.getCurrentPositionMs();
        }
    }

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        setInteractive(true);
        setFullscreen(true);
        setScreenBright(true);
        web = new WebView(this);
        Web.setup(web, new Bridge());
        setContentView(web);
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.requestFocus();
        web.loadUrl(Config.URL);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && web != null) {
                web.evaluateJavascript("(typeof onBack==='function')?(onBack(),1):0", v -> {
                    if (!"1".equals(v)) finish();
                });
            }
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public void onDetachedFromWindow() {
        ui.removeCallbacksAndMessages(null);
        if (!MusicService.isRunning()) {
            Web.setAudioFocus(this, false);
        }
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDetachedFromWindow();
    }
}
