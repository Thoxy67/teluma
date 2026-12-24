package com.thoxy.teluma

import com.thoxy.teluma.feature.Backup
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What makes a device itself in its group stays out of its backups: two devices with one id do not see each other's streams. */
class BackupTest {
    @Test fun theDevicesIdentityStaysOnIt() {
        for (k in listOf("link_id", "link_dk", "link_iroh", "link_iroh_peers", "link_code", "link_keys", "link_rights", "link_prio", "link_limits",
            "ap_adb_key", "ap_adb_port", "ap_adb_tls_port", "ap_adb_trusted", "ap_cache_hk_day", "ap_pin_fails", "remote_target")) assertTrue(k, Backup.deviceBound(k))
        // a key added to the link later is left out until someone says it may travel
        assertTrue(Backup.deviceBound("link_something_new"))
    }

    @Test fun theUsersSettingsTravel() {
        for (k in listOf("playlist_id", "pl_enabled", "accent", "pin", "ap_link_allow_zap", "ap_sport_teams", "link_nostr", "link_relays", "conn_user_3")) assertFalse(k, Backup.deviceBound(k))
    }
}
