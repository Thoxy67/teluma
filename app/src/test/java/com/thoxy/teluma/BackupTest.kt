package com.thoxy.teluma

import com.thoxy.teluma.feature.Backup
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What makes a device itself in its group stays out of its backups: two devices with one id do not see each other's streams. */
class BackupTest {
    @Test fun theDevicesIdentityStaysOnIt() {
        for (k in listOf("link_id", "link_dk", "link_iroh", "link_iroh_peers", "link_code", "link_keys", "link_rights", "link_prio", "link_limits",
            "adb_key", "adb_port", "adb_trusted")) assertTrue(k, Backup.deviceBound(k))
        // a key added to the link later is left out until someone says it may travel
        assertTrue(Backup.deviceBound("link_something_new"))
    }

    @Test fun theUsersSettingsTravel() {
        for (k in listOf("playlist_id", "pl_enabled", "accent", "pin", "link_allow_zap", "link_nostr", "link_relays", "conn_user_3")) assertFalse(k, Backup.deviceBound(k))
    }
}
