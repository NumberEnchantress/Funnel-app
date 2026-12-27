package com.otaat.funnel;

import android.content.Context;
import android.view.View;
import android.webkit.WebView;

import java.util.function.BooleanSupplier;

/**
 * The YouTube WebView, which can keep playing when the app is out of sight (background play).
 *
 * When its window is hidden (screen off, another app in front) a WebView tells Chromium, and Chromium pauses
 * the page's video. While {@code keepPlaying} says a video is playing with background play on, the window is
 * reported as still visible instead. When playback stops, {@link #release()} reports the real state, so a
 * paused page in the background does no work.
 */
final class PlayerWebView extends WebView {
    private final BooleanSupplier keepPlaying;
    private int realVisibility = View.VISIBLE;
    private boolean held;

    PlayerWebView(Context context, BooleanSupplier keepPlaying) {
        super(context);
        this.keepPlaying = keepPlaying;
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        realVisibility = visibility;
        if (visibility != View.VISIBLE && keepPlaying.getAsBoolean()) {
            held = true;
            super.onWindowVisibilityChanged(View.VISIBLE);
            return;
        }
        held = false;
        super.onWindowVisibilityChanged(visibility);
    }

    /**
     * Playback started or stopped while out of sight (the notification's buttons), or background play was
     * turned on or off: hold the window visible, or pass on its real visibility.
     */
    void release() {
        boolean keep = realVisibility != View.VISIBLE && keepPlaying.getAsBoolean();
        if (held && !keep) {
            held = false;
            super.onWindowVisibilityChanged(realVisibility);
        } else if (!held && keep) {
            held = true;
            super.onWindowVisibilityChanged(View.VISIBLE);
        }
    }
}
