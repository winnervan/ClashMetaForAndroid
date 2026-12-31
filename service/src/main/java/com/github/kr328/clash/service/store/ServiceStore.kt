package com.github.kr328.clash.service.store

import android.content.Context
import com.github.kr328.clash.common.store.Store
import com.github.kr328.clash.common.store.asStoreProvider
import com.github.kr328.clash.service.PreferenceProvider
import com.github.kr328.clash.service.model.AccessControlMode
import java.util.*

class ServiceStore(context: Context) {
    private val store = Store(
        PreferenceProvider
            .createSharedPreferencesFromContext(context)
            .asStoreProvider()
    )

    var activeProfile: UUID? by store.typedString(
        key = "active_profile",
        from = { if (it.isBlank()) null else UUID.fromString(it) },
        to = { it?.toString() ?: "" }
    )

    var bypassPrivateNetwork: Boolean by store.boolean(
        key = "bypass_private_network",
        defaultValue = true
    )

    var accessControlMode: AccessControlMode by store.enum(
        key = "access_control_mode",
        defaultValue = AccessControlMode.AcceptAll,
        values = AccessControlMode.values()
    )

    var accessControlPackages by store.stringSet(
        key = "access_control_packages",
        defaultValue = emptySet()
    )

    var dnsHijacking by store.boolean(
        key = "dns_hijacking",
        defaultValue = true
    )

    var systemProxy by store.boolean(
        key = "system_proxy",
        defaultValue = true
    )

    var allowBypass by store.boolean(
        key = "allow_bypass",
        defaultValue = true
    )

    var allowIpv6 by store.boolean(
        key = "allow_ipv6",
        defaultValue = false
    )

    var tunStackMode by store.string(
        key = "tun_stack_mode",
        defaultValue = "mips"
    )

    var dynamicNotification by store.boolean(
        key = "dynamic_notification",
        defaultValue = true
    )

    // Speed patrol: measure real download throughput of the patrol group
    // and auto-switch to the fastest leaf node when it drops too low.
    var speedPatrolEnabled by store.boolean(
        key = "speed_patrol_enabled",
        defaultValue = true
    )

    var speedPatrolGroup by store.string(
        key = "speed_patrol_group",
        defaultValue = ""
    )

    var speedPatrolIntervalMinutes by store.int(
        key = "speed_patrol_interval_minutes",
        defaultValue = 60
    )

    var speedPatrolThresholdKbps by store.int(
        key = "speed_patrol_threshold_kbps",
        defaultValue = 1024
    )

    var speedPatrolLogEnabled by store.boolean(
        key = "speed_patrol_log_enabled",
        defaultValue = false
    )

    var speedPatrolMixedPort by store.int(
        key = "speed_patrol_mixed_port",
        defaultValue = 7890
    )
}