.pragma library

function vertical(screenHeight, requestedHeight, anchor, gap) {
    const inset = 16;
    const safeHeight = Math.max(1, screenHeight - 2 * inset);
    const preferred = Math.min(requestedHeight, safeHeight);
    if (anchor) {
        const above = Math.min(safeHeight, anchor.y - gap - inset);
        const below = Math.min(safeHeight, screenHeight - inset - anchor.y - anchor.height - gap);
        const openUp = above >= preferred || above >= below;
        const room = openUp ? above : below;
        // An exceptionally short window needs a centered dialog rather
        // than an anchored panel with no usable room for its controls.
        if (room >= Math.min(132, preferred)) {
            const height = Math.min(room, preferred);
            return {height: height, y: openUp ? anchor.y - gap - height : anchor.y + anchor.height + gap,
                edge: openUp ? height : 0};
        }
    }
    return {height: preferred, y: (screenHeight - preferred) / 2, edge: 0};
}
