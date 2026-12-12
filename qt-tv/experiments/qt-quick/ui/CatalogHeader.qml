import QtQuick

// Retain only visited groups for this Catalog's lifetime. Let Loader follow the
// item's natural height; an explicit item.height binding collapses the header.
Loader {
    required property var shell
    required property bool shown
    property bool visited: false
    visible: shown
    active: shell && (visible || !shell.lazyCatalogHeaders || visited && shell.retainCatalogHeaders)
    onLoaded: {
        if (visible) visited = true;
        shell.catalogHeaderCreates++;
    }
    onVisibleChanged: if (visible && item) visited = true
}
