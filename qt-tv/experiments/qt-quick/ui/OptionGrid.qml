import QtQuick

// Large option menus instantiate the visible cells only. Each cell incubates its
// Action across frames, rather than constructing every episode during open().
Item {
    id: viewport
    property var nav
    property var shell
    property string layerName
    property int columns: 4
    property string prefix: layerName + "-option-"
    property var revealParent: null
    property alias model: grid.model
    readonly property alias contentHeight: grid.contentHeight
    readonly property alias logicalIndex: grid.logicalIndex
    signal chosen(int index)
    function reset() { grid.reset(); }
    function focusOption(index) { return grid.focusOption(index); }
    function move(index, key) { return grid.move(index, key); }

    Item {
        // Reserve room for the focused visual without increasing the
        // virtual grid's cell metrics or scrolling extent.
        readonly property real halo: 40
        anchors.fill: parent
        anchors.margins: -halo
        clip: true

        GridView {
            id: grid
            anchors.fill: parent
            anchors.margins: parent.halo
            property var nav: viewport.nav
            property var shell: viewport.shell
            property string layerName: viewport.layerName
            property int columns: viewport.columns
            property int pendingIndex: -1
            property int logicalIndex: -1
            property real offset: 0
            clip: false
            interactive: false
            reuseItems: true
            cacheBuffer: cellHeight
            cellWidth: width / columns
            cellHeight: 68
            contentY: scrollMotion.value
            function reset() { offset=0; pendingIndex=-1; logicalIndex=-1; }
            function focusOption(index) {
                if (index<0 || index>=count) return false;
                pendingIndex=index;
                logicalIndex=index;
                const top=Math.floor(index/columns)*cellHeight, bottom=top+cellHeight;
                offset=Math.max(0,Math.min(Math.max(0,contentHeight-height),top<offset?top:bottom>offset+height?bottom-height:offset));
                return tryFocus();
            }
            function tryFocus() {
                if (pendingIndex<0 || !visible) return false;
                if (!nav.set(viewport.prefix+pendingIndex)) return false;
                pendingIndex=-1;
                return true;
            }
            function move(index,key) {
                const step=key===Qt.Key_Down?columns:key===Qt.Key_Up?-columns:key===Qt.Key_Right?1:key===Qt.Key_Left?-1:0;
                if (!step) return false;
                if (pendingIndex>=0) index=pendingIndex;
                const horizontal=key===Qt.Key_Left || key===Qt.Key_Right;
                const row=Math.floor(index/columns);
                let next=index+step;
                if (horizontal) {
                    while (next>=0 && next<count && Math.floor(next/columns)===row && !model.get(next).optionEnabled)
                        next+=step;
                    if (Math.floor(next/columns)!==row) return true;
                } else {
                    // Skip empty rows and prefer the same column, even in a short last row.
                    next=-1;
                    for (let start=row*columns+step;start>=0 && start<count;start+=step) {
                        let distance=columns;
                        for(let i=start;i<Math.min(start+columns,count);++i) {
                            const dx=Math.abs(i%columns-index%columns);
                            if(dx<distance && model.get(i).optionEnabled) { next=i; distance=dx; }
                        }
                        if(next>=0) break;
                    }
                }
                if (next<0 || next>=count) {
                    if (key===Qt.Key_Up) { logicalIndex=-1; pendingIndex=-1; return false; }
                    return true;
                }
                focusOption(next);
                return true;
            }
            SpringValue {
                id: scrollMotion
                target: grid.offset
                response: .38
                damping: 1
                animations: grid.shell.animations && grid.visible
            }
            Timer {
                interval: 16
                repeat: true
                running: grid.visible && grid.enabled && grid.logicalIndex>=0 && (grid.pendingIndex>=0 || Math.abs(scrollMotion.value-grid.offset)>.1)
                onTriggered: {
                    // A pooled delegate may be retired after set() while the spring is
                    // scrolling. The logical cell owns focus until its replacement is ready.
                    const id=viewport.prefix+grid.logicalIndex;
                    if (grid.nav.current!==id || !grid.nav.usable(grid.nav.find(id))) grid.pendingIndex=grid.logicalIndex;
                    if (grid.pendingIndex>=0) grid.tryFocus();
                }
            }
            WheelHandler {
                onWheel: event => {
                    grid.logicalIndex=-1; grid.pendingIndex=-1;
                    grid.offset=Math.max(0,Math.min(Math.max(0,grid.contentHeight-grid.height),grid.offset-event.angleDelta.y));
                }
            }
            TouchScroll {
                motion: scrollMotion
                value: grid.offset
                maximum: Math.max(0,grid.contentHeight-grid.height)
                animations: grid.shell.animations
                onMoved: position => { grid.logicalIndex=-1; grid.pendingIndex=-1; grid.offset=position; }
            }
            delegate: Loader {
                id: cell
                required property int index
                required property string optionLabel
                required property bool optionSelected
                required property bool optionEnabled
                required property bool optionBusy
                required property bool optionDestructive
                width: grid.cellWidth
                height: grid.cellHeight
                // Cached rows wholly outside the logical viewport must not
                // leak into the extra shadow margin during scroll.
                visible: y + height > grid.contentY && y < grid.contentY + grid.height
                z: item && item.actionFocused ? 1 : 0
                asynchronous: true
                sourceComponent: Item {
                  readonly property alias actionFocused: option.focused
                  Action {
                    id: option
                    x: 6
                    y: 6
                    width: parent.width-12
                    height: 56
                    nav: grid.nav
                    shell: grid.shell
                    navId: viewport.prefix+cell.index
                    navLayer: grid.layerName
                    navOrder: cell.index
                    text: cell.optionLabel
                    selected: cell.optionSelected
                    enabled: cell.optionEnabled && !grid.shell.libraryBusy
                    busy: cell.optionBusy
                    destructive: cell.optionDestructive
                    flat: true
                    choice: true
                    direction: key => grid.move(cell.index,key)
                    onFocusedByRemote: grid.logicalIndex = cell.index
                    reveal: function(node) {
                        if (viewport.revealParent) viewport.revealParent(viewport);
                        const top=Math.floor(cell.index/grid.columns)*grid.cellHeight;
                        grid.offset=Math.max(0,Math.min(Math.max(0,grid.contentHeight-grid.height),top<grid.offset?top:top+grid.cellHeight>grid.offset+grid.height?top+grid.cellHeight-grid.height:grid.offset));
                    }
                    onClicked: viewport.chosen(cell.index)
                  }
                }
            }
        }
    }
}
