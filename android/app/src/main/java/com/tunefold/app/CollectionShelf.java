package com.tunefold.app;

import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A horizontal shelf of saved albums or playlists, shaped like Home's discovery
 * rails instead of the old full-width rows.
 *
 * <p>The library now has more than one kind of thing in it, and a single vertical
 * list made them read as interchangeable entries. A shelf gives each category its
 * own heading, its own count and its own place in the reading order, while the
 * tile keeps the list's verbs: open it, shuffle it, download all of it.
 */
@android.annotation.SuppressLint("ViewConstructor")
final class CollectionShelf extends LinearLayout {

    /** What a tile does with the list it shows. */
    interface Callbacks {
        void onOpen(SavedCollection collection);

        void onShuffle(SavedCollection collection);

        void onDownload(SavedCollection collection);
    }

    interface ArtworkLoader {
        void load(SavedCollection collection, ArtworkView view);
    }

    private final String heading;
    private final SectionHeader header;
    private final HorizontalScrollView scroll;
    private final LinearLayout row;
    private final List<CollectionTile> bound = new ArrayList<>();
    private final List<SavedCollection> shown = new ArrayList<>();

    private Callbacks callbacks;
    private ArtworkLoader loader;

    CollectionShelf(Context context, String heading) {
        super(context);
        DesignTokens.init(context);
        this.heading = heading == null ? "" : heading;
        setOrientation(VERTICAL);

        header = new SectionHeader(context);
        LayoutParams headerParams = new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT);
        headerParams.topMargin = DesignTokens.dp(DesignTokens.SECTION_GAP);
        headerParams.bottomMargin = DesignTokens.dp(DesignTokens.GAP_TIGHT);
        addView(header, headerParams);
        header.setTitle(this.heading, SectionHeader.NO_COUNT);

        scroll = new HorizontalScrollView(context);
        scroll.setHorizontalScrollBarEnabled(false);
        row = new LinearLayout(context);
        row.setOrientation(HORIZONTAL);
        scroll.addView(row, new LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT));
        addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT));

        setVisibility(GONE);
    }

    /**
     * Shows exactly {@code value}, reusing tiles.
     *
     * <p>Equality on the whole collection means a provider that taught us a better
     * title or cover updates the tile, while an unchanged library re-binds nothing.
     */
    void submit(List<SavedCollection> value, Callbacks callbacks, ArtworkLoader loader) {
        List<SavedCollection> next = value == null
                ? Collections.<SavedCollection>emptyList() : new ArrayList<>(value);
        if (next.equals(shown) && callbacks == this.callbacks && loader == this.loader) {
            setVisibility(next.isEmpty() ? GONE : VISIBLE);
            return;
        }
        this.callbacks = callbacks;
        this.loader = loader;
        shown.clear();
        shown.addAll(next);

        for (int index = 0; index < next.size(); index++) {
            CollectionTile tile;
            if (index < bound.size()) {
                tile = bound.get(index);
                tile.setVisibility(VISIBLE);
            } else {
                tile = new CollectionTile(getContext());
                bound.add(tile);
                row.addView(tile, new LayoutParams(DesignTokens.dp(140),
                        LayoutParams.WRAP_CONTENT));
            }
            tile.bind(next.get(index), callbacks, loader);
        }
        for (int index = next.size(); index < bound.size(); index++) {
            bound.get(index).setVisibility(GONE);
        }

        header.setTitle(heading, next.size());
        setVisibility(next.isEmpty() ? GONE : VISIBLE);
    }

    /** Test hook: how many tiles exist, including hidden ones. */
    int tileCount() { return bound.size(); }

    /**
     * One saved list as a Home-style tile with its own two actions.
     *
     * <p>The tile is tappable as a whole; the action buttons are children so a
     * finger aiming at shuffle does not also open the list.
     */
    private static final class CollectionTile extends LinearLayout {

        private final ArtworkView artwork;
        private final TextView title;
        private final TextView subtitle;
        private final TextView category;
        private final IconButton shuffle;
        private final IconButton download;

        private SavedCollection collection;
        private Callbacks callbacks;

        CollectionTile(Context context) {
            super(context);
            DesignTokens.init(context);
            setOrientation(VERTICAL);
            setGravity(Gravity.START);
            setClickable(true);
            setFocusable(true);
            setMinimumWidth(DesignTokens.dp(48));
            setMinimumHeight(DesignTokens.dp(48));
            int padding = DesignTokens.dp(DesignTokens.SPACE_2);
            setPadding(padding, padding, padding, padding);
            setBackground(IconButton.ripple(DesignTokens.Palette.RIPPLE, false));

            artwork = new ArtworkView(context);
            artwork.setCornerRadiusDp(DesignTokens.RADIUS_MEDIUM);
            addView(artwork, new LayoutParams(LayoutParams.MATCH_PARENT,
                    DesignTokens.dp(140)));

            title = label(context, DesignTokens.TYPE_BODY_SIZE,
                    DesignTokens.Palette.ON_SURFACE);
            title.setMaxLines(2);
            LayoutParams titleParams = new LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT);
            titleParams.topMargin = DesignTokens.dp(DesignTokens.SPACE_1);
            addView(title, titleParams);

            subtitle = label(context, DesignTokens.TYPE_CAPTION_SIZE,
                    DesignTokens.Palette.ON_SURFACE_MUTED);
            subtitle.setMaxLines(1);
            addView(subtitle, new LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT));

            category = label(context, DesignTokens.TYPE_LABEL_SIZE,
                    DesignTokens.Palette.ON_SURFACE_FAINT);
            category.setAllCaps(true);
            addView(category, new LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT));

            LinearLayout actions = new LinearLayout(context);
            actions.setOrientation(HORIZONTAL);
            actions.setGravity(Gravity.END);
            LayoutParams actionsParams = new LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT);
            actionsParams.topMargin = DesignTokens.dp(DesignTokens.SPACE_1);
            addView(actions, actionsParams);

            int target = DesignTokens.dp(DesignTokens.CONTROL_TARGET_OVERFLOW);
            shuffle = new IconButton(context, DesignTokens.CONTROL_TARGET_OVERFLOW,
                    DesignTokens.ICON_SIZE_SMALL);
            shuffle.setAction(Icon.SHUFFLE, "Shuffle list");
            shuffle.setOnClickListener(view -> {
                if (callbacks != null && collection != null) {
                    callbacks.onShuffle(collection);
                }
            });
            actions.addView(shuffle, new LayoutParams(target, target));

            download = new IconButton(context, DesignTokens.CONTROL_TARGET_OVERFLOW,
                    DesignTokens.ICON_SIZE_SMALL);
            download.setAction(Icon.DOWNLOAD, "Download all");
            download.setOnClickListener(view -> {
                if (callbacks != null && collection != null) {
                    callbacks.onDownload(collection);
                }
            });
            actions.addView(download, new LayoutParams(target, target));

            setOnClickListener(view -> {
                if (callbacks != null && collection != null) callbacks.onOpen(collection);
            });
        }

        void bind(SavedCollection value, Callbacks callbacks, ArtworkLoader loader) {
            collection = value;
            this.callbacks = callbacks;
            title.setText(value.title);
            subtitle.setText(value.subtitle());
            category.setText(value.isPlaylist() ? "Lista" : "Álbum");
            setContentDescription(value.title + ", " + value.subtitle());
            if (value.thumbnail.isEmpty()) {
                artwork.expectCover("");
            } else if (loader != null) {
                loader.load(value, artwork);
            }
        }

        private static TextView label(Context context, float sizeSp, int color) {
            TextView view = new TextView(context);
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
            view.setTextColor(color);
            view.setEllipsize(TextUtils.TruncateAt.END);
            view.setIncludeFontPadding(false);
            return view;
        }
    }
}
