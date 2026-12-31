import QtQuick
import QtQuick.Layouts
import org.kde.plasma.plasmoid
import org.kde.plasma.core as PlasmaCore
import org.kde.plasma.components as PlasmaComponents
import org.kde.plasma.plasma5support as Plasma5Support
import org.kde.kirigami as Kirigami

PlasmoidItem {
    id: root

    property bool awake: false
    property bool keepScreenOn: false
    readonly property string statusCommand: "redeye --status"
    readonly property string toggleCommand: "redeye --cycle"

    toolTipMainText: "RedEye"
    toolTipSubText: awake
        ? (keepScreenOn ? "Kernel + Screen — Click to allow sleep" : "Kernel Awake — Click for Kernel + Screen")
        : "Sleep Enabled — Click for Kernel Awake"

    Plasma5Support.DataSource {
        id: executable
        engine: "executable"
        connectedSources: []

        onNewData: function(sourceName, data) {
            var stdout = (data["stdout"] || "").trim()
            if (sourceName === root.statusCommand && stdout.length > 0) {
                try {
                    var parsed = JSON.parse(stdout)
                    root.awake = Boolean(parsed.awake)
                    root.keepScreenOn = Boolean(parsed.keepScreenOn)
                } catch (e) {}
            } else if (sourceName === root.toggleCommand) {
                pollTimer.restart()
                executable.connectSource(root.statusCommand)
            }
            disconnectSource(sourceName)
        }
    }

    Timer {
        id: pollTimer
        interval: 6000
        running: true
        repeat: true
        triggeredOnStart: true
        onTriggered: executable.connectSource(root.statusCommand)
    }

    function toggleRedEye() {
        executable.connectSource(root.toggleCommand)
    }

    compactRepresentation: MouseArea {
        anchors.fill: parent
        hoverEnabled: true
        onClicked: root.toggleRedEye()

        Kirigami.Icon {
            anchors.centerIn: parent
            width: Math.min(parent.width, parent.height) * 0.8
            height: width
            source: "redeye"
            opacity: root.awake ? 1.0 : 0.45
        }

        Rectangle {
            visible: root.awake
            width: 7
            height: 7
            radius: 3.5
            color: "#ffab2e"
            anchors.right: parent.right
            anchors.bottom: parent.bottom
            anchors.margins: 3
        }
    }

    fullRepresentation: Item {
        Layout.minimumWidth: 180
        Layout.minimumHeight: 72
        Layout.preferredWidth: 210
        Layout.preferredHeight: 84

        Rectangle {
            anchors.fill: parent
            anchors.margins: 6
            radius: 14
            color: root.awake ? "#26211b" : "#1a1b22"
            border.color: root.awake ? "#88ffab2e" : "#26ffffff"
            border.width: 1

            RowLayout {
                anchors.fill: parent
                anchors.margins: 12
                spacing: 10

                Kirigami.Icon {
                    source: "redeye"
                    Layout.preferredWidth: 28
                    Layout.preferredHeight: 28
                    opacity: root.awake ? 1.0 : 0.5
                }

                ColumnLayout {
                    Layout.fillWidth: true
                    spacing: 2

                    PlasmaComponents.Label {
                        text: "RedEye"
                        font.bold: true
                        color: "#ffffff"
                    }

                    PlasmaComponents.Label {
                        text: root.awake
                            ? (root.keepScreenOn ? "Kernel + Screen" : "Kernel Awake")
                            : "Sleep Enabled"
                        font.pointSize: 9
                        color: root.awake ? (root.keepScreenOn ? "#ffd036" : "#ffab2e") : "#99ffffff"
                    }
                }

                PlasmaComponents.Switch {
                    checked: root.awake
                    onToggled: root.toggleRedEye()
                }
            }

            MouseArea {
                anchors.fill: parent
                z: -1
                onClicked: root.toggleRedEye()
            }
        }
    }
}
