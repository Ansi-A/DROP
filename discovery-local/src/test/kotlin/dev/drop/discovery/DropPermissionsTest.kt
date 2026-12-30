package dev.drop.discovery

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DropPermissionsTest {

    @Test
    fun `API 26 to 32 requests fine location and no nearby wifi or post notifications`() {
        for (sdk in listOf(26, 28, 29, 31, 32)) {
            val discovery = DropPermissions.requiredDiscoveryPermissions(sdk)
            assertEquals(listOf(DropPermissions.PERM_ACCESS_FINE_LOCATION), discovery)
            assertTrue(DropPermissions.requiredNotificationPermissions(sdk).isEmpty())
            val expectedMedia = if (sdk <= 28) {
                listOf(DropPermissions.PERM_READ_EXTERNAL_STORAGE, DropPermissions.PERM_WRITE_EXTERNAL_STORAGE)
            } else {
                listOf(DropPermissions.PERM_READ_EXTERNAL_STORAGE)
            }
            assertEquals(expectedMedia, DropPermissions.requiredMediaPermissions(sdk))
            assertFalse(DropPermissions.requiredRuntimePermissions(sdk).contains(DropPermissions.PERM_NEARBY_WIFI_DEVICES))
        }
    }

    @Test
    fun `API 33 to 35 requests NEARBY_WIFI_DEVICES and POST_NOTIFICATIONS without location`() {
        for (sdk in listOf(33, 34, 35)) {
            val discovery = DropPermissions.requiredDiscoveryPermissions(sdk)
            assertEquals(listOf(DropPermissions.PERM_NEARBY_WIFI_DEVICES), discovery)
            assertEquals(listOf(DropPermissions.PERM_POST_NOTIFICATIONS), DropPermissions.requiredNotificationPermissions(sdk))
            val expectedMedia = if (sdk >= 34) {
                listOf(
                    DropPermissions.PERM_READ_MEDIA_IMAGES,
                    DropPermissions.PERM_READ_MEDIA_VIDEO,
                    DropPermissions.PERM_READ_MEDIA_AUDIO,
                    DropPermissions.PERM_READ_MEDIA_VISUAL_USER_SELECTED,
                )
            } else {
                listOf(
                    DropPermissions.PERM_READ_MEDIA_IMAGES,
                    DropPermissions.PERM_READ_MEDIA_VIDEO,
                    DropPermissions.PERM_READ_MEDIA_AUDIO,
                )
            }
            assertEquals(expectedMedia, DropPermissions.requiredMediaPermissions(sdk))
            assertFalse(DropPermissions.requiredRuntimePermissions(sdk).contains(DropPermissions.PERM_ACCESS_FINE_LOCATION))
            assertFalse(DropPermissions.requiredRuntimePermissions(sdk).contains(DropPermissions.PERM_READ_EXTERNAL_STORAGE))
        }
    }
}
