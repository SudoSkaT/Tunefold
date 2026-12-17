package com.tunefold.app;

import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * One saved album or playlist in L1K3D.
 *
 * <p>It looks like a track row because it belongs to the same library, but its
 * verbs are the list's: open it, shuffle it, download all of it. The like button
 * is intentionally absent here — the row only exists because the list is already
 * saved — and its removal lives in the detail surface, where the whole list is in
 * view and removing it is not an accident.
 */
final class CollectionRow extends LinearLayout {

    interface Callbacks {
        void onOpen(CollectionRow row);

        void onShuffle(CollectionRow row);

        void onDownload(CollectionRow row);
    }

    interface ArtworkLoader {
        /** Loads the list's cover into {@code view}, deduplicated by its identity. */
        void load(SavedCollection collection, ArtworkView view);
    }

    private final ArtworkView artwork;
    private final TextView title;
    private final TextView subtitle;
    private final IconButton shuffle;
    private final IconButton download;
    private final Callbacks callbacks;

    private SavedCollection collection;

    CollectionRow(Context context, Callbacks callbacks) {
        super(context);
        DesignTokens.init(context);
        this.callbacks = callbacks;
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setMinimumHeight(DesignTokens.dp(DesignTokens.ROW_HEIGHT));
        setClickable(true);
        setFocusable(true);
        setBackground(IconButton.ripple(DesignTokens.Palette.RIPPLE, false));

        artwork = new ArtworkView(context);
        artwork.setCornerRadiusDp(DesignTokens.RADIUS_ARTWORK_THUMB);
        int thumb = DesignTokens.dp(DesignTokens.ARTWORK_THUMB);
        LayoutParams artParams = new LayoutParams(thumb, thumb);
        artParams.rightMargin = DesignTokens.dp(DesignTokens.ROW_GAP);
        addView(artwork, artParams);

        LinearLayout text = new LinearLayout(context);
        text.setOrientation(VERTICAL);
        LayoutParams textParams = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        textParams.rightMargin = DesignTokens.dp(DesignTokens.GAP);
        addView(text, textParams);

        title = new TextView(context);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, DesignTokens.TYPE_BODY_SIZE);
        title.setTextColor(DesignTokens.Palette.ON_SURFACE);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(title, new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT));

        subtitle = new TextView(context);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, DesignTokens.TYPE_CAPTION_SIZE);
        subtitle.setTextColor(DesignTokens.Palette.ON_SURFACE_MUTED);
        subtitle.setMaxLines(1);
        subtitle.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(subtitle, new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT));

        shuffle = new IconButton(context);
        shuffle.setAction(Icon.SHUFFLE, "Shuffle list");
        shuffle.setOnClickListener(view -> {
            if (callbacks != null) callbacks.onShuffle(this);
        });
        addView(shuffle, new LayoutParams(DesignTokens.dp(DesignTokens.CONTROL_TARGET),
                DesignTokens.dp(DesignTokens.CONTROL_TARGET)));

        download = new IconButton(context);
        download.setAction(Icon.DOWNLOAD, "Download all");
        download.setOnClickListener(view -> {
            if (callbacks != null) callbacks.onDownload(this);
        });
        addView(download, new LayoutParams(DesignTokens.dp(DesignTokens.CONTROL_TARGET),
                DesignTokens.dp(DesignTokens.CONTROL_TARGET)));

        setOnClickListener(view -> {
            if (callbacks != null) callbacks.onOpen(this);
        });
    }

    /** Points the row at a list; a repeated bind with the same object costs no text. */
    void bind(SavedCollection value, ArtworkLoader loader) {
        collection = value;
        title.setText(value.title);
        subtitle.setText(value.subtitle());
        setContentDescription(value.title + ", " + value.subtitle());
        if (value.thumbnail.isEmpty()) {
            artwork.expectCover("");
        } else if (loader != null) {
            loader.load(value, artwork);
        }
    }

    SavedCollection collection() { return collection; }

    /** Applies a cover decoded for the list currently bound here. */
    void setArtwork(String identity, android.graphics.Bitmap bitmap) {
        artwork.setCover(identity, bitmap);
    }

    ArtworkView artwork() { return artwork; }

    /** True while the row still shows {@code value}. */
    boolean isBoundTo(SavedCollection value) {
        return collection != null && collection.equals(value);
    }

    /** Enables or disables the list actions while a batch is being launched. */
    void setActionsEnabled(boolean enabled) {
        shuffle.setEnabled(enabled);
        download.setEnabled(enabled);
        shuffle.setAlpha(enabled ? 1f : 0.5f);
        download.setAlpha(enabled ? 1f : 0.5f);
    }

    /** For a caller that wants the download affordance to wear its result. */
    void setDownloaded(boolean downloaded) {
        download.setAction(downloaded ? Icon.DOWNLOADED : Icon.DOWNLOAD,
                downloaded ? "Downloaded" : "Download all");
    }
}
