package com.limelight.ui;

import android.annotation.TargetApi;
import android.content.ClipData;
import android.content.Context;
import android.os.Build;
import android.text.ClipboardManager;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;

import com.limelight.utils.ExternalDisplayControlActivity;

public class StreamView extends SurfaceView {
    private double desiredAspectRatio;
    private InputCallbacks inputCallbacks;
    private boolean fillDisplay = false;

    // When enabled, we expose an InputConnection so that soft keyboards can send
    // commitText() events (e.g. swipe typing). Default disabled.
    private boolean commitTextEnabled = false;

    public void setDesiredAspectRatio(double aspectRatio) {
        this.desiredAspectRatio = aspectRatio;
    }

    public void setInputCallbacks(InputCallbacks callbacks) {
        this.inputCallbacks = callbacks;
    }

    public void setFillDisplay(boolean fillDisplay) {
        this.fillDisplay = fillDisplay;
    }

    public void setCommitTextEnabled(boolean enabled) {
        this.commitTextEnabled = enabled;
        // Request focus so that IME targets this view when enabled
        if (enabled) {
            setFocusableInTouchMode(true);
            requestFocus();
        }
    }

    public StreamView(Context context) {
        super(context);
        init();
    }

    public StreamView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public StreamView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    public StreamView(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
        init();
    }

    private void init() {
        // Keep stylus strokes (S Pen) on the stream instead of letting the handwriting IME claim them (ported from @Yundi339, qiin2333/moonlight-vplus#634)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setAutoHandwritingEnabled(false);
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        // If no fixed aspect ratio has been provided, simply use the default onMeasure() behavior
        if (desiredAspectRatio == 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            return;
        }

        // Based on code from: https://www.buzzingandroid.com/2012/11/easy-measuring-of-custom-views-with-specific-aspect-ratio/
        int widthSize = MeasureSpec.getSize(widthMeasureSpec);
        int heightSize = MeasureSpec.getSize(heightMeasureSpec);

        int measuredHeight, measuredWidth;
        if (fillDisplay) {
            if (widthSize < heightSize * desiredAspectRatio) {
                measuredHeight = heightSize;
                measuredWidth = (int)(heightSize * desiredAspectRatio);
            } else {
                measuredWidth = widthSize;
                measuredHeight = (int)(widthSize / desiredAspectRatio);
            }
        }
        else {
            if (widthSize > heightSize * desiredAspectRatio) {
                measuredHeight = heightSize;
                measuredWidth = (int)(measuredHeight * desiredAspectRatio);
            } else {
                measuredWidth = widthSize;
                measuredHeight = (int)(measuredWidth / desiredAspectRatio);
            }
        }

        setMeasuredDimension(measuredWidth, measuredHeight);
    }

    @Override
    public boolean onKeyPreIme(int keyCode, KeyEvent event) {
        // This callbacks allows us to override dumb IME behavior like when
        // Samsung's default keyboard consumes Shift+Space.
        if (inputCallbacks != null) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (inputCallbacks.handleKeyDown(event)) {
                    return true;
                }
            }
            else if (event.getAction() == KeyEvent.ACTION_UP) {
                if (inputCallbacks.handleKeyUp(event)) {
                    return true;
                }
            }
        }

        return super.onKeyPreIme(keyCode, event);
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (inputCallbacks != null && !inputCallbacks.isOnExternalDisplay()) {
            // We don't handle focus change on the Game activity when external display controller presents
            inputCallbacks.handleFocusChange(hasWindowFocus);
        }
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return commitTextEnabled || super.onCheckIsTextEditor();
    }

    @Override
    public android.view.inputmethod.InputConnection onCreateInputConnection(android.view.inputmethod.EditorInfo outAttrs) {
        if (!commitTextEnabled) {
            return super.onCreateInputConnection(outAttrs);
        }

        // Full text editor attributes matching EditText so keyboards like Microsoft SwiftKey
        // keep their top toolbar (clipboard/predictions/copy-paste) visible
        outAttrs.inputType = android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | android.text.InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
        outAttrs.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN;
        outAttrs.initialSelStart = 0;
        outAttrs.initialSelEnd = 0;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            outAttrs.setInitialSurroundingText("");
        }

        return new android.view.inputmethod.BaseInputConnection(this, true) {
            private String composingText = "";

            {
                android.text.Editable ed = getEditable();
                if (ed != null) {
                    android.text.Selection.setSelection(ed, ed.length());
                }
            }

            private void sendDiff(String oldText, String newText) {
                if (inputCallbacks == null) return;
                int common = 0;
                int maxCommon = Math.min(oldText.length(), newText.length());
                while (common < maxCommon && oldText.charAt(common) == newText.charAt(common)) {
                    common++;
                }
                int toDelete = oldText.length() - common;
                if (toDelete > 0) {
                    inputCallbacks.handleDeleteSurroundingText(toDelete, 0);
                }
                if (common < newText.length()) {
                    inputCallbacks.handleCommitText(newText.substring(common));
                }
            }

            private void trimBufferIfNeeded() {
                android.text.Editable ed = getEditable();
                if (ed != null && ed.length() > 128) {
                    ed.delete(0, ed.length() - 64);
                    android.text.Selection.setSelection(ed, ed.length());
                }
            }

            @Override
            public android.view.inputmethod.ExtractedText getExtractedText(
                    android.view.inputmethod.ExtractedTextRequest request, int flags) {
                android.view.inputmethod.ExtractedText et = new android.view.inputmethod.ExtractedText();
                android.text.Editable ed = getEditable();
                if (ed != null) {
                    et.text = ed.toString();
                    et.startOffset = 0;
                    et.partialStartOffset = -1;
                    et.partialEndOffset = -1;
                    int selStart = android.text.Selection.getSelectionStart(ed);
                    int selEnd = android.text.Selection.getSelectionEnd(ed);
                    et.selectionStart = selStart >= 0 ? selStart : ed.length();
                    et.selectionEnd = selEnd >= 0 ? selEnd : ed.length();
                } else {
                    et.text = "";
                    et.startOffset = 0;
                    et.selectionStart = 0;
                    et.selectionEnd = 0;
                }
                return et;
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                String next = text != null ? text.toString() : "";
                sendDiff(composingText, next);
                composingText = next;
                boolean res = super.setComposingText(text, newCursorPosition);
                trimBufferIfNeeded();
                return res;
            }

            @Override
            public boolean finishComposingText() {
                composingText = "";
                return super.finishComposingText();
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                String next = text != null ? text.toString() : "";
                if (!composingText.isEmpty()) {
                    sendDiff(composingText, next);
                    composingText = "";
                } else if (inputCallbacks != null && !next.isEmpty()) {
                    inputCallbacks.handleCommitText(next);
                }
                boolean res = super.commitText(text, newCursorPosition);
                trimBufferIfNeeded();
                return res;
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                if (!composingText.isEmpty() && beforeLength > 0) {
                    int keep = Math.max(0, composingText.length() - beforeLength);
                    composingText = composingText.substring(0, keep);
                }
                if (inputCallbacks != null) {
                    inputCallbacks.handleDeleteSurroundingText(beforeLength, afterLength);
                }
                return super.deleteSurroundingText(beforeLength, afterLength);
            }
        };
    }

    public interface InputCallbacks {
        boolean handleKeyUp(KeyEvent event);
        boolean handleKeyDown(KeyEvent event);
        boolean handleCommitText(CharSequence text);
        boolean handleDeleteSurroundingText(int beforeLength, int afterLength);
        boolean handleFocusChange(boolean hasWindowFocus);
        boolean isOnExternalDisplay();
    }
}
