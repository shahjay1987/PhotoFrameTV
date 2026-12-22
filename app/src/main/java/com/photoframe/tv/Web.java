package com.photoframe.tv;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.WebSettings;
import android.webkit.WebView;

final class Web {
    private static AudioFocusRequest focusRequest;
    private static final AudioManager.OnAudioFocusChangeListener FOCUS_LISTENER = focusChange -> {
        // Keep WebView playback responsive to transient focus changes without crashing
    };

    private Web() {}

    /**
     * Requests or abandons Android music audio focus so built-in TV audio cleanly
     * pauses any stray background player (such as Symfonium).
     * Expose from MainActivity's AndroidApp bridge as:
     *   @JavascriptInterface public void audioFocus(boolean gain) { Web.setAudioFocus(this, gain); }
     */
    static void setAudioFocus(Context c, boolean gain) {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (gain) {
                if (focusRequest == null) {
                    AudioAttributes attrs = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build();
                    focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(attrs)
                            .setOnAudioFocusChangeListener(FOCUS_LISTENER)
                            .build();
                }
                am.requestAudioFocus(focusRequest);
            } else if (focusRequest != null) {
                am.abandonAudioFocusRequest(focusRequest);
            }
        } else {
            if (gain) {
                //noinspection deprecation
                am.requestAudioFocus(FOCUS_LISTENER, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            } else {
                //noinspection deprecation
                am.abandonAudioFocus(FOCUS_LISTENER);
            }
        }
    }

    /** Sends media playback keys or TV volume adjustments to Android TV / active music player (e.g. Symfonium). */
    static void mediaKey(Context c, String which) {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am == null || which == null) return;

        switch (which) {
            case "volume_up":
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
                return;
            case "volume_down":
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
                return;
            case "volume_mute":
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI);
                return;
            default:
                break;
        }

        int code;
        if ("next".equals(which)) {
            code = KeyEvent.KEYCODE_MEDIA_NEXT;
        } else if ("play_pause".equals(which)) {
            code = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        } else {
            code = KeyEvent.KEYCODE_MEDIA_PREVIOUS;
        }
        long t = SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0));
        am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0));
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    static void setup(WebView w, Object bridge) {
        WebView.setWebContentsDebuggingEnabled(true);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        w.setKeepScreenOn(true);
        w.setBackgroundColor(Color.BLACK);
        w.setOverScrollMode(View.OVER_SCROLL_NEVER);
        w.setVerticalScrollBarEnabled(false);
        w.setHorizontalScrollBarEnabled(false);
        if (bridge != null) w.addJavascriptInterface(bridge, "AndroidApp");
    }
}
