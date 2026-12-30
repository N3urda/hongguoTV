.pragma library

var dodgeGray = 94 / 255;

function layers(selected, focus) {
    const f = Math.max(0, Math.min(1, focus));
    return [selected ? .36 * (1 - f) : 0,
            (selected ? .16 : 0) * (1 - f) + f];
}

function darkInk(focus) {
    return focus >= .42;
}

function channel(base, dodge, lighten) {
    const dodged = Math.min(1, base / (1 - dodgeGray));
    const mixed = base + (dodged - base) * dodge;
    // Lighten with white is max(mixed, 1), then interpolate by opacity.
    return mixed + (1 - mixed) * lighten;
}
