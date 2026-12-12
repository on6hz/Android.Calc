package com.on6hz.desmoscalc;

import android.content.Context;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.webkit.WebView;

/**
 * Custom WebView tuned for:
 * - Numeric 123 keyboard mode by default (including after Enter creates a new row)
 * - Direct interception of copy hotkeys (',' left, Tab right, Space full row)
 * - Direct interception of Back key pre-IME to distinguish deliberate keyboard dismissal
 */
public class CalcWebView extends WebView {

    public interface KeyActionListener {
        void onCopyAction(String mode);
        void onUnicodeSymbol(String symbol);
        void onEnterOrInputActivity();
        void onBackPressedToDismissIme();
    }

    private KeyActionListener keyActionListener;

    public CalcWebView(Context context) {
        super(context);
        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    public void setKeyActionListener(KeyActionListener listener) {
        this.keyActionListener = listener;
    }

    @Override
    public boolean dispatchKeyEventPreIme(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_DOWN) {
            if (keyActionListener != null) {
                keyActionListener.onBackPressedToDismissIme();
            }
        }
        return super.dispatchKeyEventPreIme(event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        boolean noMeta = !event.hasModifiers(
                KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON | KeyEvent.META_META_ON);

        if (code == KeyEvent.KEYCODE_F5 && noMeta) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                evaluateJavascript("window.__calcResetAll && window.__calcResetAll()", null);
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_R && event.isCtrlPressed()
                && !event.isAltPressed() && !event.isMetaPressed()) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                evaluateJavascript("window.__calcResetAll && window.__calcResetAll()", null);
            }
            return true;
        }

        if (noMeta) {
            String mode = mapKeyCodeToCopyMode(code);
            if (mode != null) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    notifyCopy(mode);
                }
                return true;
            }
            if ((code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER)
                    && event.getAction() == KeyEvent.ACTION_DOWN) {
                notifyInputActivity();
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        InputConnection base = super.onCreateInputConnection(outAttrs);
        // Request numeric 123 mode from Multiling O Keyboard while keeping normal Enter key
        outAttrs.inputType = InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL
                | InputType.TYPE_NUMBER_FLAG_SIGNED;
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE
                | EditorInfo.IME_FLAG_NO_ENTER_ACTION
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN;

        if (base == null) {
            return null;
        }
        return new InputConnectionWrapper(base, true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                notifyInputActivity();
                String handled = interceptSpecialText(text);
                if (handled == null) {
                    return true;
                }
                return super.commitText(handled, newCursorPosition);
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                notifyInputActivity();
                String handled = interceptSpecialText(text);
                if (handled == null) {
                    return true;
                }
                return super.setComposingText(handled, newCursorPosition);
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                int code = event.getKeyCode();
                String mode = mapKeyCodeToCopyMode(code);
                if (mode != null) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        notifyCopy(mode);
                    }
                    return true;
                }
                if ((code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER)
                        && event.getAction() == KeyEvent.ACTION_DOWN) {
                    notifyInputActivity();
                }
                return super.sendKeyEvent(event);
            }
        };
    }

    private String mapKeyCodeToCopyMode(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_COMMA:
            case KeyEvent.KEYCODE_NUMPAD_COMMA:
                return "left";
            case KeyEvent.KEYCODE_TAB:
                return "right";
            case KeyEvent.KEYCODE_SPACE:
                return "all";
            default:
                return null;
        }
    }

    private String interceptSpecialText(CharSequence text) {
        if (text == null || text.length() == 0) {
            return "";
        }
        String str = text.toString();
        String lastCopyAction = null;
        StringBuilder remaining = null;

        for (int i = 0; i < str.length(); i++) {
            char ch = str.charAt(i);
            if (ch == ',') {
                lastCopyAction = "left";
                if (remaining == null) remaining = new StringBuilder(str.substring(0, i));
            } else if (ch == '\t') {
                lastCopyAction = "right";
                if (remaining == null) remaining = new StringBuilder(str.substring(0, i));
            } else if (ch == ' ') {
                lastCopyAction = "all";
                if (remaining == null) remaining = new StringBuilder(str.substring(0, i));
            } else if (ch == '×') {
                if (remaining == null) remaining = new StringBuilder(str.substring(0, i));
                remaining.append('*');
            } else if (ch == '÷') {
                if (remaining == null) remaining = new StringBuilder(str.substring(0, i));
                remaining.append('/');
            } else if (ch == '−') {
                if (remaining == null) remaining = new StringBuilder(str.substring(0, i));
                remaining.append('-');
            } else if (ch == '²' || ch == '³' || ch == '√' || ch == 'π') {
                if (remaining == null) remaining = new StringBuilder(str.substring(0, i));
                notifyUnicode(String.valueOf(ch));
            } else if (remaining != null) {
                remaining.append(ch);
            }
        }

        if (lastCopyAction != null) {
            notifyCopy(lastCopyAction);
        }
        if (remaining == null) {
            return str;
        }
        return remaining.length() == 0 ? null : remaining.toString();
    }

    private void notifyCopy(String mode) {
        if (keyActionListener != null) {
            post(() -> keyActionListener.onCopyAction(mode));
        }
    }

    private void notifyUnicode(String symbol) {
        if (keyActionListener != null) {
            post(() -> keyActionListener.onUnicodeSymbol(symbol));
        }
    }

    private void notifyInputActivity() {
        if (keyActionListener != null) {
            post(() -> keyActionListener.onEnterOrInputActivity());
        }
    }
}
