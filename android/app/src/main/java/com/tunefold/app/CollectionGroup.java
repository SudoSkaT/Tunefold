package com.tunefold.app;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.List;

/**
 * The saved-list block at the top of L1K3D.
 *
 * <p>Deliberately its own group rather than more track rows: an album or a
 * playlist is not a member of the library the way a song is, and mixing it into
 * the track list would make the heading's count lie about what it is counting.
 * The rows are pooled like the track list's, because save/remove can re-render
 * the block while the user is reading it.
 */
final class CollectionGroup extends LinearLayout {

    private final SectionHeader header;
    private final LinearLayout rows;
    private final List<CollectionRow> bound = new ArrayList<>();
    private final List<SavedCollection> shown = new ArrayList<>();

    CollectionGroup(Context context, String heading) {
        super(context);
        DesignTokens.init(context);
        setOrientation(VERTICAL);

        header = new SectionHeader(context);
        LayoutParams headerParams = new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT);
        headerParams.topMargin = DesignTokens.dp(DesignTokens.SECTION_GAP);
        headerParams.bottomMargin = DesignTokens.dp(DesignTokens.GAP_TIGHT);
        addView(header, headerParams);
        header.setTitle(heading, SectionHeader.NO_COUNT);

        rows = new LinearLayout(context);
        rows.setOrientation(VERTICAL);
        addView(rows, new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT));

        setVisibility(GONE);
    }

    /**
     * Shows exactly {@code collections}, reusing rows.
     *
     * <p>Equality on the whole {@link SavedCollection} means a provider that
     * taught us a better title or cover updates the row, while an unchanged
     * library re-binds nothing.
     */
    void submit(List<SavedCollection> collections, CollectionRow.Callbacks callbacks,
            CollectionRow.ArtworkLoader loader) {
        List<SavedCollection> value = collections == null ? new ArrayList<>() : collections;
        if (value.equals(shown)) {
            // The rows are already right; only a fresh decode can be worth asking
            // for, and the loader is the same object across renders.
            setVisibleGroup(!value.isEmpty());
            return;
        }
        shown.clear();
        shown.addAll(value);

        for (int index = 0; index < value.size(); index++) {
            CollectionRow row;
            if (index < bound.size()) {
                row = bound.get(index);
                row.setVisibility(VISIBLE);
            } else {
                row = new CollectionRow(getContext(), callbacks);
                bound.add(row);
                rows.addView(row, new LayoutParams(LayoutParams.MATCH_PARENT,
                        LayoutParams.WRAP_CONTENT));
            }
            row.bind(value.get(index), loader);
        }
        for (int index = value.size(); index < bound.size(); index++) {
            bound.get(index).setVisibility(GONE);
        }

        header.setTitle("Listas guardadas", value.size());
        setVisibleGroup(!value.isEmpty());
    }

    /** Whether the block is taking part in the page. */
    void setVisibleGroup(boolean visible) {
        setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    /** The saved lists currently shown, in display order. */
    List<SavedCollection> shown() { return java.util.Collections.unmodifiableList(shown); }

    /** Test hook: how many rows exist, including hidden ones. */
    int rowCount() { return bound.size(); }
}
