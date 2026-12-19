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
                moveTo(28f, 23f)
                curveTo(26f, 23f, 25f, 25f, 26f, 27f)
                lineTo(30f, 33f)
                curveTo(31f, 34f, 32f, 35f, 34f, 35f)
                lineTo(55f, 35f)
                curveTo(66f, 35f, 72f, 43f, 72f, 54f)
                curveTo(72f, 65f, 66f, 73f, 55f, 73f)
                lineTo(32f, 73f)
                curveTo(30f, 73f, 29f, 74f, 28f, 76f)
                lineTo(24f, 82f)
                curveTo(23f, 84f, 24f, 86f, 26f, 86f)
                lineTo(56f, 86f)
                curveTo(75f, 86f, 85f, 73f, 85f, 54f)
                curveTo(85f, 35f, 75f, 23f, 56f, 23f)
                close()
            }
            // Top right-pointing arrow
            path(
                fill = SolidColor(Color.White),
                pathFillType = PathFillType.NonZero,
            ) {
                moveTo(21f, 51f)
                curveTo(23f, 44f, 27f, 40f, 33f, 40f)
                lineTo(51f, 40f)
                lineTo(51f, 35.5f)
                curveTo(51f, 34.4f, 52.3f, 33.8f, 53.1f, 34.5f)
                lineTo(63.5f, 43.5f)
                curveTo(64.2f, 44.1f, 64.2f, 45.2f, 63.5f, 45.8f)
                lineTo(53.1f, 54.5f)
                curveTo(52.3f, 55.2f, 51f, 54.6f, 51f, 53.5f)
                lineTo(51f, 49f)
                lineTo(30f, 49f)
                curveTo(26f, 49f, 23.5f, 50f, 21f, 51f)
                close()
            }
            // Bottom left-pointing arrow
            path(
                fill = SolidColor(Color.White),
                pathFillType = PathFillType.NonZero,
            ) {
                moveTo(65f, 58f)
                curveTo(63f, 64f, 59f, 67f, 53f, 67f)
                lineTo(35f, 67f)
                lineTo(35f, 71.5f)
                curveTo(35f, 72.6f, 33.7f, 73.2f, 32.9f, 72.5f)
                lineTo(22.5f, 63.5f)
                curveTo(21.8f, 62.9f, 21.8f, 61.8f, 22.5f, 61.2f)
                lineTo(32.9f, 52.5f)
                curveTo(33.7f, 51.8f, 35f, 52.4f, 35f, 53.5f)
                lineTo(35f, 58f)
                lineTo(56f, 58f)
                curveTo(60f, 58f, 62.5f, 57.5f, 65f, 58f)
                close()
            }
        }.build()
    }
}
