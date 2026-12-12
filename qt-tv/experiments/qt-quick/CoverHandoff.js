.pragma library

// Share one spring in both directions. Before drawing the actual card again,
// the travelling layer must already occupy its exact, live rectangle.
const docked = .005;
const sourceVisible = .0038;
const overlayGone = .0012;

function smooth(value) {
    const t = Math.max(0, Math.min(1, value));
    return t * t * (3 - 2 * t);
}

function geometry(progress) {
    // An affine projection of the spring, not a second easing curve.
    // Reserve only its practically stationary tail for the texture handoff.
    return Math.max(0, (progress - docked) / (1 - docked));
}

function sourceOpacity(progress) {
    return 1 - smooth((progress - sourceVisible) / (docked - sourceVisible));
}

function overlayOpacity(progress) {
    return smooth((progress - overlayGone) / (sourceVisible - overlayGone));
}
