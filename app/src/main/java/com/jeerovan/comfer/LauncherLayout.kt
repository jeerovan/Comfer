package com.jeerovan.comfer

import com.jeerovan.comfer.data.RoomDataSnapshot
import com.jeerovan.comfer.data.WidgetPlacementEntity
import com.jeerovan.comfer.notifications.NotificationSettingsBackup
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Portable Home metadata. A missing setting is invalid. An explicit null resets
 * that key to the launcher's default. Never serialize a backup wholesale. */
@Serializable
internal data class LauncherLayout(
    val version: Int,
    val apps: LauncherAppPlacement,
    val settings: Map<String, String?>,
    val locale: String,
    val widgets: List<Placement>,
    val wallpaper: LauncherWallpaper? = null,
    val notifications: NotificationSettingsBackup = NotificationSettingsBackup(),
) {
    @Serializable
    data class Placement(
        val id: String, val slot: String,
        val providerPackage: String, val providerClass: String,
        val gridX: Int, val gridY: Int, val spanX: Int, val spanY: Int,
    ) {
        init {
            require(id.matches(Regex("[0-9a-f]{64}")) && slot in LEGACY_WIDGET_SLOTS)
            require(providerPackage.isNotBlank() && providerClass.isNotBlank())
            require(gridX >= 0 && gridY >= 0 && spanX > 0 && spanY > 0)
        }
    }

    init {
        require(version == 1 && settings.keys == keys)
        notifications.validate()
        require(locale.isEmpty() || locale.matches(Regex("[A-Za-z0-9-]{1,128}")))
        require(widgets.distinctBy { it.id }.size == widgets.size)
        settings.forEach { (key, value) ->
            if (value != null) when (key) {
                in flags -> require(value == "true" || value == "false")
                in integers -> require(value.toIntOrNull() != null)
                in decimals -> require(value.toFloatOrNull()?.isFinite() == true)
            }
        }
    }

    /** Only replace Home keys. The receiving phone owns its credentials,
     * folder permissions, onboarding and module privacy choices. */
    fun restoredPreferences(
        local: Map<String, String>, imagePath: String?, restoredAt: Long = System.currentTimeMillis(),
    ): Map<String, String> {
        require((wallpaper == null) == (imagePath == null))
        return (local - restoredKeys).toMutableMap().apply {
            settings.forEach { (key, value) -> if (value != null) put(key, value) }
            if (imagePath != null) {
                put("background_image", imagePath)
                // Count delivery as this device's rotation. Without a local timestamp the
                // startup worker immediately replaces the photo. Daily uses periodStart
                // until the first local rotation supplies its own folder/solar period key.
                put("wallpaper_last_success", restoredAt.toString())
                put("image_data", Json.encodeToString(ImageData(0, imagePath)))
            }
        }
    }

    /** Portable placements never authorize an Android host ID. */
    fun pendingWidgetRows() = widgetRows(emptyList(), "")

    fun widgetRows(local: List<WidgetPlacementEntity>, deviceId: String): List<WidgetPlacementEntity> {
        val bindings = local.associate { page ->
            page.slot to Json.decodeFromString<List<PersistableBoundWidget>>(page.widgetsJson)
                .associateBy { portableId(it, deviceId) }
        }
        return widgets.groupBy { it.slot }.map { (slot, placements) ->
            val rows = placements.map { item ->
                val current = bindings[slot]?.get(item.id)?.takeIf {
                    it.providerPackage == item.providerPackage && it.providerClass == item.providerClass
                }
                PersistableBoundWidget(current?.widgetId ?: 0, item.providerPackage, item.providerClass,
                    item.gridX, item.gridY, item.spanX, item.spanY, item.id, current?.pending ?: true)
            }
            WidgetPlacementEntity(slot, Json.encodeToString(rows))
        }
    }

    private fun mergedWidgets(base: LauncherLayout, latest: LauncherLayout): List<Placement> {
        if (widgets == base.widgets) return latest.widgets
        if (latest.widgets == base.widgets) return widgets
        val old = base.widgets.associateBy { it.id }
        val local = widgets.associateBy { it.id }
        val remote = latest.widgets.associateBy { it.id }
        return (local.keys + remote.keys).mapNotNull { id ->
            if (local[id] == old[id]) remote[id] else local[id]
        }.sortedBy { it.slot }
    }

    fun encode(): String = Json.encodeToString(this)

    /** A folder rotation can change the local image while saving another setting. */
    fun forPublication(base: LauncherLayout, manualWallpaper: Boolean) =
        if (manualWallpaper) this else copy(wallpaper = base.wallpaper)

    /** Replay authored changes only. The caller supplies the portable layout
     * after the user action, never a device's filtered rendering of Home. */
    fun rebase(base: LauncherLayout, latest: LauncherLayout): LauncherLayout {
        val edited = settings.filter { (key, value) -> base.settings.getValue(key) != value }
        fun <T> changed(old: T, local: T, remote: T) = if (local == old) remote else local
        val a = base.notifications
        val b = notifications
        val c = latest.notifications
        return latest.copy(
            notifications = c.copy(
                paused = changed(a.paused, b.paused, c.paused),
                pinned = changed(a.pinned, b.pinned, c.pinned),
                protectedApps = changed(a.protectedApps, b.protectedApps, c.protectedApps),
                chronological = changed(a.chronological, b.chronological, c.chronological),
                quietSchedule = changed(a.quietSchedule, b.quietSchedule, c.quietSchedule),
                historyEnabled = changed(a.historyEnabled, b.historyEnabled, c.historyEnabled),
                historyDays = changed(a.historyDays, b.historyDays, c.historyDays),
                historyExcludedApps = changed(a.historyExcludedApps, b.historyExcludedApps, c.historyExcludedApps),
                rules = changed(a.rules, b.rules, c.rules),
            ),
            settings = latest.settings + edited,
            locale = if (locale == base.locale) latest.locale else locale,
            apps = if (apps == base.apps) latest.apps else apps,
            wallpaper = if (wallpaper == base.wallpaper) latest.wallpaper else wallpaper,
            widgets = mergedWidgets(base, latest),
        )
    }

    companion object {
        private fun names(value: String) = value.trim().split(Regex("\\s+")).toSet()
        private val flags = names("""
            analog_clock time_has_shadow date_has_shadow show_weather_widget weather_use_fahrenheit
            show_battery_icon show_battery_percentage show_notifications_row show_app_titles
            show_themed_text widget_glass_effect fixed_widget_positions wallpaper_motion
            wallpaper_on_lock_screen custom_widgets alphabetical_order themed_icons auto_wallpaper
            monochrome battery_saver_mode top_bar_visible left_swipe_widgets right_swipe_widgets
        """)
        private val integers = names("""
            clock_bg_color clock_bg_alpha clock_size clock_hour_color clock_hour_alpha
            clock_minute_color clock_minute_alpha time_font_size time_font_color time_font_alpha
            time_layout_id time_angle time_radius time_shadow_color date_font_size date_font_color
            date_font_alpha date_layout_id date_angle date_radius date_shadow_color weather_color
            weather_alpha weather_font_size battery_color battery_alpha battery_size notification_color
            notification_alpha notification_size notification_layout_id drawer_height drawer_offset icon_size
        """)
        private val decimals = buildSet {
            add("circular_drawer_scroll_speed")
            for (id in listOf("time", "date", "weather", "battery", "notifications")) {
                for (orientation in WidgetLayoutOrientation.entries) for (axis in listOf("x", "y"))
                    add(widgetPositionPreferenceKey(id, axis, orientation))
            }
            add(widgetHeightPreferenceKey("time"))
            add(widgetHeightPreferenceKey("date"))
        }
        internal val keys = flags + integers + decimals + names("""
            time_format time_font_name time_font_weight date_font_name date_font_weight
            battery_font_name battery_font_weight icon_shape icon_pack_package user_name
            quick_apps_layout app_drawer_layout wallpaper_frequency keyboard_locale
            left_swipe_app right_swipe_app Pattern_TopLeft Pattern_TopRight Pattern_BottomRight
            Pattern_BottomLeft Pattern_Center
        """)

        internal val restoredKeys = keys + names("""
            background_image wallpaper_uri applied_wallpaper_image wallpaper_set
            image_data temp_image_data image_available wallpaper_light_bg wallpaper_light_fg
            wallpaper_dark_bg wallpaper_dark_fg wallpaper_text_fg wallpaper_text_bg wallpaper_glass_tint
            wallpaper_widget_backdrop wallpaper_local_palette
            wallpaper_last_success wallpaper_last_period wallpaper_pending_period
        """)

        private fun portableId(w: PersistableBoundWidget, deviceId: String) =
            w.portableId ?: EnrollmentCrypto.hex(EnrollmentCrypto.tuple(
                "comfer", 1, "launcher-widget", deviceId, w.widgetId, w.providerPackage, w.providerClass
            ))

        fun capture(
            room: RoomDataSnapshot, preferences: Map<String, String>, locale: String,
            deviceId: String, restoredIds: Map<Int, String> = emptyMap(),
        ): LauncherLayout {
            require(deviceId.isNotBlank())
            require(room.widgetPlacements.distinctBy { it.slot }.size == room.widgetPlacements.size)
            val placements = room.widgetPlacements.sortedBy { it.slot }.flatMap { row ->
                require(row.slot in LEGACY_WIDGET_SLOTS)
                Json.decodeFromString<List<PersistableBoundWidget>>(row.widgetsJson).map { w ->
                    val id = w.portableId ?: restoredIds[w.widgetId] ?: portableId(w, deviceId)
                    Placement(id, row.slot, w.providerPackage, w.providerClass, w.gridX, w.gridY, w.spanX, w.spanY)
                }
            }
            return LauncherLayout(1, LauncherAppPlacement.capture(room), keys.associateWith(preferences::get),
                locale, placements)
        }
    }
}
