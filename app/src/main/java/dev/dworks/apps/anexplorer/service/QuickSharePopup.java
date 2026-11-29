package dev.dworks.apps.anexplorer.service;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatDelegate;
import androidx.appcompat.view.ContextThemeWrapper;

import dev.dworks.apps.anexplorer.R;
import dev.dworks.apps.anexplorer.misc.CrashReportingManager;
import dev.dworks.apps.anexplorer.setting.AppSettings;

/**
 * Quick Share's pop-up in the top corner of the TV, over whatever is on screen and styled after
 * the TV's own: it asks about an incoming share with its PIN, says briefly that it's arriving,
 * then how it ended. TV notifications neither pop up nor show actions, and this doesn't take the viewer away
 * from what they are watching. It needs Display over other apps; only asking takes the remote.
 * Call it on the main thread.
 */
public final class QuickSharePopup {

    /** How long the outcome stays up */
    private static final long RESULT_MILLIS = 8000;
    /** How long saying the files are coming stays up; the app shows how far they've got */
    private static final long RECEIVING_MILLIS = 1000;

    /** The transfer the pop-up asks about, or -1, so the app's own screens don't ask again */
    private static volatile int sAskingId = -1;

    private final Context context;
    private final WindowManager windowManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideRunnable = this::hide;

    private final View root;
    private final TextView title;
    private final TextView text;
    private final TextView pin;
    private final View buttons;
    private final View accept;
    private boolean attached;

    /** The transfer the card is about, asked about or arriving, or -1 */
    private int transferId = -1;
    private boolean receiving;
    private String deviceName;
    /** The last share asked about, whose sender stays known after the card goes */
    private int namedId = -1;

    QuickSharePopup(Context service) {
        Context window = service;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Display display = service.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
            window = service.createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        }
        ContextThemeWrapper themed = new ContextThemeWrapper(window, R.style.DocumentsTheme);
        themed.applyOverrideConfiguration(themeConfiguration(service));
        context = themed;
        windowManager = (WindowManager) window.getSystemService(Context.WINDOW_SERVICE);

        root = new FrameLayout(context) {
            /** Back turns the share down, as it does in the app */
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && sAskingId != -1) {
                    if (event.getAction() == KeyEvent.ACTION_UP) {
                        answer(false);
                    }
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        // The margin the TV's own pop-ups keep from the corner, with room for the shadow
        int margin = context.getResources().getDimensionPixelSize(R.dimen.quickshare_popup_margin);
        root.setPadding(margin, margin, margin, margin);
        LayoutInflater.from(context).inflate(R.layout.quickshare_popup, (FrameLayout) root, true);
        title = root.findViewById(R.id.title);
        text = root.findViewById(R.id.text);
        pin = root.findViewById(R.id.pin);
        buttons = root.findViewById(R.id.buttons);
        accept = root.findViewById(R.id.accept);
        accept.setOnClickListener(v -> answer(true));
        root.findViewById(R.id.decline).setOnClickListener(v -> answer(false));
    }

    static boolean canShow(Context context) {
        return Settings.canDrawOverlays(context);
    }

    /** Whether the pop-up is asking about a share, so nothing else needs to */
    public static boolean isAsking() {
        return sAskingId != -1;
    }

    /** Asks about an incoming share; false if the pop-up can't be shown */
    boolean ask(int id, String device, String fileSummary, String pinCode) {
        handler.removeCallbacks(hideRunnable);
        transferId = id;
        receiving = false;
        deviceName = device;
        namedId = id;
        title.setText(device);
        text.setText(fileSummary);
        pin.setVisibility(pinCode != null ? View.VISIBLE : View.GONE);
        if (pinCode != null) {
            pin.setText(context.getString(R.string.quickshare_receive_pin, pinCode));
        }
        buttons.setVisibility(View.VISIBLE);
        if (!show(true)) {
            transferId = -1;
            return false;
        }
        sAskingId = id;
        accept.requestFocus();
        return true;
    }

    /** The share was accepted, here or elsewhere, and its files are coming */
    void receiving(int id) {
        if (id == transferId && !receiving) {
            showReceiving();
        }
    }

    /** How a share ended, for a few seconds */
    void result(String resultTitle, String resultText) {
        handler.removeCallbacks(hideRunnable);
        sAskingId = -1;
        transferId = -1;
        receiving = false;
        title.setText(resultTitle);
        text.setText(resultText);
        pin.setVisibility(View.GONE);
        buttons.setVisibility(View.GONE);
        if (show(false)) {
            handler.postDelayed(hideRunnable, RESULT_MILLIS);
        }
    }

    /** "From" the sender of the share the card is about, or {@code fallback} */
    String fromTitle(int id, String fallback) {
        return id == namedId && deviceName != null
                ? context.getString(R.string.quickshare_receive_from, deviceName) : fallback;
    }

    /** The share is over; any outcome worth showing came through {@link #result} first */
    void finished(int id) {
        if (id == transferId) {
            hide();
        }
    }

    void hide() {
        handler.removeCallbacks(hideRunnable);
        sAskingId = -1;
        transferId = -1;
        receiving = false;
        if (attached) {
            windowManager.removeViewImmediate(root);
            attached = false;
        }
    }

    private void answer(boolean yes) {
        int id = transferId;
        if (id == -1) {
            return;
        }
        sAskingId = -1;
        QuickShareReceiveService.respond(context.getApplicationContext(), id, yes);
        if (yes) {
            showReceiving();
        } else {
            hide();
        }
    }

    private void showReceiving() {
        sAskingId = -1;
        receiving = true;
        title.setText(context.getString(R.string.quickshare_popup_receiving, deviceName));
        pin.setVisibility(View.GONE);
        buttons.setVisibility(View.GONE);
        if (show(false)) {
            handler.postDelayed(hideRunnable, RECEIVING_MILLIS);
        }
    }

    /** Only a card asking takes the remote, and wakes the TV from its screensaver to be seen */
    private boolean show(boolean asking) {
        int flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
        if (asking) {
            flags |= WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        } else {
            // Not FLAG_NOT_TOUCHABLE: Android draws windows that let touches through at most 80%
            // opaque, and a TV has no touch to let through
            flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        }
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.END;
        params.windowAnimations = android.R.style.Animation_Toast;
        params.setTitle("QuickSharePopup");
        try {
            if (attached) {
                windowManager.updateViewLayout(root, params);
            } else {
                windowManager.addView(root, params);
                attached = true;
            }
            return true;
        } catch (RuntimeException e) {
            // Display over other apps was taken away
            CrashReportingManager.logException(e);
            return false;
        }
    }

    /** The app's dark or light setting, which services don't otherwise get */
    private static Configuration themeConfiguration(Context context) {
        Configuration config = new Configuration();
        int mode;
        try {
            mode = Integer.parseInt(AppSettings.getThemeStyle());
        } catch (NumberFormatException e) {
            mode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        }
        int night = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (mode == AppCompatDelegate.MODE_NIGHT_YES) {
            night = Configuration.UI_MODE_NIGHT_YES;
        } else if (mode == AppCompatDelegate.MODE_NIGHT_NO) {
            night = Configuration.UI_MODE_NIGHT_NO;
        }
        config.uiMode = (context.getResources().getConfiguration().uiMode & ~Configuration.UI_MODE_NIGHT_MASK) | night;
        return config;
    }
}
