import QtQuick

QtObject {
    id: nav
    property var canvas
    property var shell
    // Membership is read by functions. In-place changes notify nodeCount,
    // so reactive consumers must not bind directly to nodes.length.
    property var nodes: []
    // Pooled delegates can change navId without unregistering.
    property var lookup: Object.create(null)
    property int nodeCount: 0
    property string current: ""
    property string layer: "page"
    property real lastBack: -1000
    property int inputRevision: 0
    function noteInput() { ++inputRevision; }
    property string armedTarget: ""
    property int armedKey: 0
    function register(node) {
        if (shell.compactNavigationRegistry) nodes.push(node);
        else nodes = nodes.concat([node]);
        nodeCount = nodes.length;
        if (node.navId === current && node.navLayer === layer)
            Qt.callLater(() => {
                if (node.navId === current && node.navLayer === layer && usable(node))
                    set(node);
            });
    }
    function unregister(node) {
        lookup = Object.create(null);
        const id = node.navId, oldLayer = node.navLayer, wasCurrent = current === id;
        if (shell.compactNavigationRegistry) {
            let index = nodes.indexOf(node);
            while (index >= 0) {
                nodes.splice(index, 1);
                index = nodes.indexOf(node);
            }
        } else nodes = nodes.filter(n => n !== node);
        nodeCount = nodes.length;
        if (wasCurrent)
            Qt.callLater(() => {
                if (current !== id || layer !== oldLayer)
                    return;
                const replacement = find(id);
                if (usable(replacement))
                    set(replacement);
                else if (!shell.modals.length && !shell.opened && !shell.details)
                    shell.enterPage(false);
            });
    }
    function repair(node) {
        const id = node.navId, targetLayer = node.navLayer;
        if (current === id && !usable(node))
            Qt.callLater(() => {
                if (current === id && !usable(find(id)))
                    first(targetLayer);
            });
    }
    function find(key) {
        // Retained hidden menus may share a depth-based ID with the active menu.
        const hit = lookup[key];
        if (hit && hit.navId === key && usable(hit)) return hit;
        let found = nodes.find(n => n && n.navId === key && usable(n));
        if (!found && shell && shell.materializeNavigationTarget) {
            shell.materializeNavigationTarget(key);
            found = nodes.find(n => n && n.navId === key && usable(n));
        }
        if (found) lookup[key] = found;
        return found || nodes.find(n => n && n.navId === key) || null;
    }
    function usable(n) {
        return n && n.visible && n.enabled && n.navEnabled && n.width > 0 && n.height > 0;
    }
    function set(key, userInput) {
        if (userInput) noteInput();
        const n = typeof key === "string" ? find(key) : key;
        if (!usable(n))
            return false;
        current = n.navId;
        layer = n.navLayer;
        if (n.reveal)
            n.reveal(n);
        n.forceActiveFocus(Qt.OtherFocusReason);
        n.focusedByRemote();
        return true;
    }
    function first(target) {
        let best = null;
        for (const node of nodes)
            if (node && node.navLayer === target && usable(node) && (!best || node.navOrder < best.navOrder))
                best = node;
        return best ? set(best) : false;
    }
    function rect(n) {
        const p = n.mapToItem(canvas, 0, 0);
        return {
            x: p.x + n.width / 2,
            y: p.y + n.height / 2
        };
    }
    function moveSidebar(key, node) {
        if (key === Qt.Key_Right) {
            shell.enterPage(false);
        } else if (key === Qt.Key_Up || key === Qt.Key_Down) {
            // Row order is stable even while the rail changes width.
            const step = key === Qt.Key_Down ? 1 : -1;
            let next = null, closest = Infinity;
            for (const candidate of nodes) {
                if (!usable(candidate) || candidate.navLayer !== "sidebar")
                    continue;
                const distance = (candidate.navOrder - node.navOrder) * step;
                if (distance > 0 && distance < closest) {
                    closest = distance;
                    next = candidate;
                }
            }
            if (next)
                set(next);
        }
    }
    function move(key) {
        // Virtual menus navigate by logical cell even between delegate instances.
        const modal = shell.modalItems[shell.modalItems.length-1];
        if (modal && modal.navigateOptions && modal.navigateOptions(key)) return;
        const n = find(current);
        if (!usable(n)) {
            first(layer);
            return;
        }
        if (layer === "sidebar") {
            moveSidebar(key, n);
            return;
        }
        if (n.direction && n.direction(key))
            return;
        const vertical = key === Qt.Key_Up || key === Qt.Key_Down;
        const forward = key === Qt.Key_Down || key === Qt.Key_Right;
        const origin = rect(n);
        const candidates = [];
        for (const node of nodes) {
            if (node === n || !usable(node) || node.navLayer !== layer)
                continue;
            const p = rect(node), dx = p.x - origin.x, dy = p.y - origin.y;
            const distance = (vertical ? dy : dx) * (forward ? 1 : -1);
            if (distance > 12 && (vertical || Math.abs(dy) < 12))
                candidates.push({
                    node: node,
                    distance: distance,
                    cross: Math.abs(dx)
                });
        }
        if (candidates.length) {
            let best = candidates[0];
            for (const c of candidates)
                if (c.distance < best.distance) best = c;
            if (vertical) {
                const limit = best.distance + 12;
                for (const c of candidates)
                    if (c.distance <= limit && (c.cross < best.cross ||
                        (c.cross === best.cross && c.distance < best.distance))) best = c;
            }
            set(best.node);
        } else if (key === Qt.Key_Left && layer === "page")
            shell.focusSidebar();
    }
    function release(event) {
        if (event.key !== armedKey)
            return;
        const node = find(armedTarget), fire = node && current === armedTarget && usable(node);
        if (node && node.armed !== undefined)
            node.armed = false;
        armedKey = 0;
        armedTarget = "";
        if (fire)
            node.activate();
    }
    function key(event) {
        noteInput();
        const code = event.key;
        if (runtime.desktop && (code === Qt.Key_F11 || code === Qt.Key_Escape && shell.visibility === 5)) {
            shell.visibility === 5 ? shell.showNormal() : shell.showFullScreen();
            return;
        }
        if (code === Qt.Key_Back || code === Qt.Key_Escape) {
            const now = Date.now();
            if (now - lastBack < 150)
                return;
            lastBack = now;
            shell.back();
            return;
        }
        if (shell.opened && !shell.details && !shell.modals.length) {
            if (runtime.windowedInput && code === Qt.Key_Space) {
                if (!event.isAutoRepeat) shell.togglePlayback();
                return;
            }
            if (runtime.desktop && !event.isAutoRepeat && code === Qt.Key_F) {
                shell.visibility === 5 ? shell.showNormal() : shell.showFullScreen();
                return;
            }
            const waking = !shell.controlsVisible;
            shell.wakeControls();
            if (waking)
                return;
        }
        if ([Qt.Key_Left, Qt.Key_Right, Qt.Key_Up, Qt.Key_Down].indexOf(code) >= 0) {
            move(code);
            return;
        }
        if (code === Qt.Key_Return || code === Qt.Key_Enter || code === Qt.Key_Select || code === Qt.Key_Space) {
            if (event.isAutoRepeat)
                return;
            const node = find(current);
            if (usable(node)) {
                armedTarget = current;
                armedKey = code;
                if (node.armed !== undefined)
                    node.armed = true;
            }
            return;
        }
        if (code === Qt.Key_Menu && shell.opened) {
            if (shell.modals.length)
                shell.closePanel();
            else
                shell.openInteractions();
        }
    }
}
