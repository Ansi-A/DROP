package dev.drop.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Crisp, zero-dependency monochrome vector icons (24dp viewport, 2dp stroke)
 * so DROP stays ultra-lightweight (~1.2 MB release APK) without material-icons-extended bloat.
 */
object DropIcons {

    private fun strokeIcon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply(block).build()

    private fun ImageVector.Builder.strokePath(block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathFillType = PathFillType.NonZero,
            pathBuilder = block,
        )
    }

    /** Diagonal up-right send icon */
    val Send: ImageVector by lazy {
        strokeIcon("Send") {
            strokePath {
                moveTo(7f, 17f)
                lineTo(17f, 7f)
                moveTo(8f, 7f)
                lineTo(17f, 7f)
                lineTo(17f, 16f)
            }
        }
    }

    /** Diagonal down-left receive icon */
    val Receive: ImageVector by lazy {
        strokeIcon("Receive") {
            strokePath {
                moveTo(17f, 7f)
                lineTo(7f, 17f)
                moveTo(16f, 17f)
                lineTo(7f, 17f)
                lineTo(7f, 8f)
            }
        }
    }

    /** Clean back chevron */
    val Back: ImageVector by lazy {
        strokeIcon("Back") {
            strokePath {
                moveTo(15f, 18f)
                lineTo(9f, 12f)
                lineTo(15f, 6f)
            }
        }
    }

    /** Forward chevron */
    val ChevronRight: ImageVector by lazy {
        strokeIcon("ChevronRight") {
            strokePath {
                moveTo(9f, 6f)
                lineTo(15f, 12f)
                lineTo(9f, 18f)
            }
        }
    }

    /** Folder / Received files icon */
    val Folder: ImageVector by lazy {
        strokeIcon("Folder") {
            strokePath {
                moveTo(3f, 7f)
                curveTo(3f, 5.9f, 3.9f, 5f, 5f, 5f)
                lineTo(9.5f, 5f)
                lineTo(11.5f, 7.5f)
                lineTo(19f, 7.5f)
                curveTo(20.1f, 7.5f, 21f, 8.4f, 21f, 9.5f)
                lineTo(21f, 17f)
                curveTo(21f, 18.1f, 20.1f, 19f, 19f, 19f)
                lineTo(5f, 19f)
                curveTo(3.9f, 19f, 3f, 18.1f, 3f, 17f)
                close()
            }
        }
    }

    /** 4-square Apps grid icon */
    val Apps: ImageVector by lazy {
        strokeIcon("Apps") {
            strokePath {
                moveTo(4f, 4f); lineTo(10f, 4f); lineTo(10f, 10f); lineTo(4f, 10f); close()
                moveTo(14f, 4f); lineTo(20f, 4f); lineTo(20f, 10f); lineTo(14f, 10f); close()
                moveTo(4f, 14f); lineTo(10f, 14f); lineTo(10f, 20f); lineTo(4f, 20f); close()
                moveTo(14f, 14f); lineTo(20f, 14f); lineTo(20f, 20f); lineTo(14f, 20f); close()
            }
        }
    }

    /** Photos icon */
    val Photo: ImageVector by lazy {
        strokeIcon("Photo") {
            strokePath {
                moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 19f); lineTo(4f, 19f); close()
                moveTo(4f, 15f); lineTo(9f, 10f); lineTo(14f, 15f); lineTo(17f, 12f); lineTo(20f, 15f)
            }
        }
    }

    /** Video play triangle inside frame */
    val Video: ImageVector by lazy {
        strokeIcon("Video") {
            strokePath {
                moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 19f); lineTo(4f, 19f); close()
                moveTo(10f, 9f); lineTo(16f, 12f); lineTo(10f, 15f); close()
            }
        }
    }

    /** Audio / Music waveform icon */
    val Audio: ImageVector by lazy {
        strokeIcon("Audio") {
            strokePath {
                moveTo(5f, 10f); lineTo(5f, 14f)
                moveTo(9f, 6f); lineTo(9f, 18f)
                moveTo(13f, 8f); lineTo(13f, 16f)
                moveTo(17f, 5f); lineTo(17f, 19f)
                moveTo(21f, 10f); lineTo(21f, 14f)
            }
        }
    }

    /** Document / File icon */
    val FileDoc: ImageVector by lazy {
        strokeIcon("FileDoc") {
            strokePath {
                moveTo(6f, 3f); lineTo(14f, 3f); lineTo(19f, 8f); lineTo(19f, 21f); lineTo(6f, 21f); close()
                moveTo(14f, 3f); lineTo(14f, 8f); lineTo(19f, 8f)
            }
        }
    }

    /** QR Code icon */
    val QrCode: ImageVector by lazy {
        strokeIcon("QrCode") {
            strokePath {
                moveTo(4f, 4f); lineTo(10f, 4f); lineTo(10f, 10f); lineTo(4f, 10f); close()
                moveTo(14f, 4f); lineTo(20f, 4f); lineTo(20f, 10f); lineTo(14f, 10f); close()
                moveTo(4f, 14f); lineTo(10f, 14f); lineTo(10f, 20f); lineTo(4f, 20f); close()
                moveTo(14f, 14f); lineTo(16f, 14f)
                moveTo(18f, 14f); lineTo(20f, 14f); lineTo(20f, 16f)
                moveTo(14f, 18f); lineTo(14f, 20f); lineTo(18f, 20f)
                moveTo(20f, 19f); lineTo(20f, 20f)
            }
        }
    }

    /** Hotspot / Wi-Fi arcs icon */
    val Hotspot: ImageVector by lazy {
        strokeIcon("Hotspot") {
            strokePath {
                moveTo(5f, 9f); curveTo(9f, 5.5f, 15f, 5.5f, 19f, 9f)
                moveTo(8f, 12.5f); curveTo(10.5f, 10.5f, 13.5f, 10.5f, 16f, 12.5f)
                moveTo(12f, 17f); lineTo(12f, 17.1f)
            }
        }
    }

    /** Search icon */
    val Search: ImageVector by lazy {
        strokeIcon("Search") {
            strokePath {
                moveTo(11f, 4f)
                curveTo(14.87f, 4f, 18f, 7.13f, 18f, 11f)
                curveTo(18f, 14.87f, 14.87f, 18f, 11f, 18f)
                curveTo(7.13f, 18f, 4f, 14.87f, 4f, 11f)
                curveTo(4f, 7.13f, 7.13f, 4f, 11f, 4f)
                moveTo(16.2f, 16.2f)
                lineTo(20f, 20f)
            }
        }
    }

    /** Refresh icon */
    val Refresh: ImageVector by lazy {
        strokeIcon("Refresh") {
            strokePath {
                moveTo(20f, 12f)
                curveTo(20f, 16.4f, 16.4f, 20f, 12f, 20f)
                curveTo(7.6f, 20f, 4f, 16.4f, 4f, 12f)
                curveTo(4f, 7.6f, 7.6f, 4f, 12f, 4f)
                curveTo(15f, 4f, 17.6f, 5.6f, 19f, 8f)
                moveTo(19f, 4f); lineTo(19f, 8f); lineTo(15f, 8f)
            }
        }
    }

    /** Install / Download-to-tray icon */
    val Install: ImageVector by lazy {
        strokeIcon("Install") {
            strokePath {
                moveTo(12f, 4f); lineTo(12f, 15f)
                moveTo(8f, 11f); lineTo(12f, 15f); lineTo(16f, 11f)
                moveTo(4f, 19f); lineTo(20f, 19f)
            }
        }
    }

    /** Open external icon */
    val OpenExternal: ImageVector by lazy {
        strokeIcon("OpenExternal") {
            strokePath {
                moveTo(14f, 4f); lineTo(20f, 4f); lineTo(20f, 10f)
                moveTo(10f, 14f); lineTo(20f, 4f)
                moveTo(19f, 14f); lineTo(19f, 19f); lineTo(5f, 19f); lineTo(5f, 5f); lineTo(10f, 5f)
            }
        }
    }

    /** Delete / Trash icon */
    val Delete: ImageVector by lazy {
        strokeIcon("Delete") {
            strokePath {
                moveTo(4f, 7f); lineTo(20f, 7f)
                moveTo(9f, 4f); lineTo(15f, 4f)
                moveTo(6f, 7f); lineTo(7f, 20f); lineTo(17f, 20f); lineTo(18f, 7f)
            }
        }
    }

    /** Copy icon */
    val Copy: ImageVector by lazy {
        strokeIcon("Copy") {
            strokePath {
                moveTo(9f, 9f); lineTo(20f, 9f); lineTo(20f, 20f); lineTo(9f, 20f); close()
                moveTo(5f, 15f); lineTo(4f, 15f); lineTo(4f, 4f); lineTo(15f, 4f); lineTo(15f, 5f)
            }
        }
    }

    /** Add / Plus icon */
    val Add: ImageVector by lazy {
        strokeIcon("Add") {
            strokePath {
                moveTo(12f, 5f); lineTo(12f, 19f)
                moveTo(5f, 12f); lineTo(19f, 12f)
            }
        }
    }

    /** Checkmark icon */
    val Check: ImageVector by lazy {
        strokeIcon("Check") {
            strokePath {
                moveTo(5f, 12f); lineTo(10f, 17f); lineTo(19f, 7f)
            }
        }
    }

    /** Close / Cancel X icon */
    val Close: ImageVector by lazy {
        strokeIcon("Close") {
            strokePath {
                moveTo(6f, 6f); lineTo(18f, 18f)
                moveTo(18f, 6f); lineTo(6f, 18f)
            }
        }
    }

    /** Info circle icon for Privacy & About sheet */
    val Info: ImageVector by lazy {
        strokeIcon("Info") {
            strokePath {
                moveTo(12f, 3f)
                curveTo(16.97f, 3f, 21f, 7.03f, 21f, 12f)
                curveTo(21f, 16.97f, 16.97f, 21f, 12f, 21f)
                curveTo(7.03f, 21f, 3f, 16.97f, 3f, 12f)
                curveTo(3f, 7.03f, 7.03f, 3f, 12f, 3f)
                moveTo(12f, 11f); lineTo(12f, 16f)
                moveTo(12f, 8f); lineTo(12f, 8.1f)
            }
        }
    }

    /** Shield / Privacy lock icon */
    val Shield: ImageVector by lazy {
        strokeIcon("Shield") {
            strokePath {
                moveTo(12f, 3f)
                lineTo(19f, 6f)
                lineTo(19f, 11.5f)
                curveTo(19f, 16f, 16f, 19.5f, 12f, 21f)
                curveTo(8f, 19.5f, 5f, 16f, 5f, 11.5f)
                lineTo(5f, 6f)
                close()
                moveTo(9.5f, 12f); lineTo(11.3f, 13.8f); lineTo(14.8f, 10.2f)
            }
        }
    }

    /** Laptop / PC icon for cross-platform Windows · Linux · macOS transfer */
    val Laptop: ImageVector by lazy {
        strokeIcon("Laptop") {
            strokePath {
                moveTo(4f, 6f); lineTo(20f, 6f); lineTo(20f, 16f); lineTo(4f, 16f); close()
                moveTo(2f, 19f); lineTo(22f, 19f)
            }
        }
    }

    /** Official DROP brand mark: sweeping stylized D with bidirectional transfer arrows */
    val DropLogo: ImageVector by lazy {
        ImageVector.Builder(
            name = "DropLogo",
            defaultWidth = 56.dp,
            defaultHeight = 56.dp,
            viewportWidth = 108f,
            viewportHeight = 108f,
        ).apply {
            // Sweeping D shell
            path(
                fill = SolidColor(Color.White),
                pathFillType = PathFillType.NonZero,
            ) {
                moveTo(29f, 18f)
                curveTo(27f, 18f, 26f, 20.2f, 27.2f, 22f)
                lineTo(32.5f, 30f)
                curveTo(33.4f, 31.3f, 34.8f, 32f, 36.4f, 32f)
                lineTo(54f, 32f)
                curveTo(66.5f, 32f, 73f, 41.2f, 73f, 54f)
                curveTo(73f, 66.8f, 66.5f, 76f, 54f, 76f)
                lineTo(34.5f, 76f)
                curveTo(32.8f, 76f, 31.3f, 76.8f, 30.4f, 78.2f)
                lineTo(25.2f, 86f)
                curveTo(24f, 87.8f, 25.2f, 90f, 27.4f, 90f)
                lineTo(55f, 90f)
                curveTo(76.5f, 90f, 88f, 75.5f, 88f, 54f)
                curveTo(88f, 32.5f, 76.5f, 18f, 55f, 18f)
                close()
            }
            // Top right-pointing arrow
            path(
                fill = SolidColor(Color.White),
                pathFillType = PathFillType.NonZero,
            ) {
                moveTo(20f, 51.5f)
                curveTo(21.8f, 43.5f, 26.2f, 39f, 33f, 39f)
                lineTo(49.5f, 39f)
                lineTo(49.5f, 34.2f)
                curveTo(49.5f, 33f, 50.9f, 32.3f, 51.8f, 33.1f)
                lineTo(63.2f, 43f)
                curveTo(64f, 43.7f, 64f, 44.9f, 63.2f, 45.6f)
                lineTo(51.8f, 55.1f)
                curveTo(50.9f, 55.9f, 49.5f, 55.2f, 49.5f, 54f)
                lineTo(49.5f, 49f)
                lineTo(30.5f, 49f)
                curveTo(26f, 49f, 22.8f, 50f, 20f, 51.5f)
                close()
            }
            // Bottom left-pointing arrow
            path(
                fill = SolidColor(Color.White),
                pathFillType = PathFillType.NonZero,
            ) {
                moveTo(66.5f, 57f)
                curveTo(64.7f, 64.8f, 60.2f, 69f, 53.5f, 69f)
                lineTo(37f, 69f)
                lineTo(37f, 73.8f)
                curveTo(37f, 75f, 35.6f, 75.7f, 34.7f, 74.9f)
                lineTo(23.3f, 65f)
                curveTo(22.5f, 64.3f, 22.5f, 63.1f, 23.3f, 62.4f)
                lineTo(34.7f, 52.9f)
                curveTo(35.6f, 52.1f, 37f, 52.8f, 37f, 54f)
                lineTo(37f, 59f)
                lineTo(56f, 59f)
                curveTo(60.5f, 59f, 63.7f, 58.2f, 66.5f, 57f)
                close()
            }
        }.build()
    }
}
