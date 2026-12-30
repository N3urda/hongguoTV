.pragma library

// Port of updateSpringExact from the HID input demo, index.html.
// Convert an Apple-style response to stiffness at unit mass. Retargeting
// keeps velocity in real seconds; the frame delta is never rescaled.
function profile(response, dampingRatio) {
    const omega = 2 * Math.PI / response;
    return {mass: 1, stiffness: omega * omega, dampingRatio};
}
const positionEpsilon = .001;
const velocityEpsilon = .015;

function step(x, v, target, dt, profile) {
    return updateSpringExact(x, v, target, dt, profile.mass, profile.stiffness, profile.dampingRatio);
}

function updateSpringExact(x, v, target, dt, mass, stiffness, dampingRatio) {
  const omega = Math.sqrt(stiffness / mass);
  const zeta = dampingRatio;
  const y = x - target;
  let y1;
  let v1;

  if (zeta < 1) {
    const omegaD = omega * Math.sqrt(1 - zeta * zeta);
    const e = Math.exp(-zeta * omega * dt);
    const cosTerm = Math.cos(omegaD * dt);
    const sinTerm = Math.sin(omegaD * dt);
    y1 = e * (y * cosTerm + ((v + zeta * omega * y) / omegaD) * sinTerm);
    v1 = e * (v * cosTerm - ((omega * omega * y + zeta * omega * v) / omegaD) * sinTerm);
  } else if (Math.abs(zeta - 1) < 1e-6) {
    const e = Math.exp(-omega * dt);
    y1 = e * (y + (v + omega * y) * dt);
    v1 = e * (v - omega * (v + omega * y) * dt);
  } else {
    const s = Math.sqrt(zeta * zeta - 1);
    const r1 = -omega * (zeta - s);
    const r2 = -omega * (zeta + s);
    const c1 = (v - r2 * y) / (r1 - r2);
    const c2 = (r1 * y - v) / (r1 - r2);
    const e1 = Math.exp(r1 * dt);
    const e2 = Math.exp(r2 * dt);
    y1 = c1 * e1 + c2 * e2;
    v1 = c1 * r1 * e1 + c2 * r2 * e2;
  }

  return { x: target + y1, v: v1 };
}
