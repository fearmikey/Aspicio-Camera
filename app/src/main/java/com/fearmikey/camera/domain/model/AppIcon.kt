package com.fearmikey.camera.domain.model

/**
 * The launcher icons the user can pick in Settings > App icon: one aperture-A design in eight
 * colors (tools/app-icons/generate.py draws them). Each is an `<activity-alias>` of MainActivity
 * in AndroidManifest.xml; exactly one alias is enabled, and the launcher shows its icon.
 *
 * The enabled alias is the only record of the choice (no preference): a stored value could
 * disagree with what the launcher shows, e.g. after a backup restore, which brings back
 * preferences but not component states. LauncherIconSwitcher reads and writes it.
 */
enum class AppIcon(
    /** `android:name` of the alias, relative to the package (keep in step with the manifest). */
    val alias: String,
    val label: String,
) {
    ORIGINAL(".IconOriginal", "Original"),
    NIGHT(".IconNight", "Night"),
    AMBER(".IconAmber", "Amber"),
    PAPER(".IconPaper", "Paper"),
    LENS_BARREL(".IconLensBarrel", "Lens barrel"),
    GLASS_GLOW(".IconGlassGlow", "Glass glow"),
    COATED(".IconCoated", "Coated"),
    SOFT(".IconSoft", "Soft");

    /** Whether the manifest declares this alias enabled (the state of a fresh install). */
    val enabledByDefault: Boolean get() = this == DEFAULT

    companion object {
        /** Enabled in the manifest; also the app's own icon (`@mipmap/ic_launcher`). */
        val DEFAULT = ORIGINAL

        /**
         * The icon the launcher shows, from each alias's component state ([ComponentState]).
         * An alias the user picked (ENABLED) wins over one enabled only by the manifest: after an
         * update that changed the default, both can be on until [cleanupPlan] runs.
         * Falls back to [DEFAULT] when no alias is enabled (should not happen; the launcher
         * would then show no icon at all, and picking one in Settings fixes it).
         */
        fun current(state: (AppIcon) -> ComponentState): AppIcon =
            entries.firstOrNull { state(it) == ComponentState.ENABLED }
                ?: entries.firstOrNull { isEnabled(it, state(it)) } ?: DEFAULT

        /**
         * Changes that leave only [current] enabled (empty when it already is the only one).
         * Needed after an update that changed [DEFAULT]: someone who had picked another icon
         * keeps it ENABLED, while the new default's alias, never touched, is now enabled by the
         * manifest too, so the launcher would show two icons.
         */
        fun cleanupPlan(state: (AppIcon) -> ComponentState): List<Pair<AppIcon, Boolean>> =
            switchPlan(current(state), state)

        fun isEnabled(icon: AppIcon, state: ComponentState): Boolean = when (state) {
            ComponentState.DEFAULT -> icon.enabledByDefault
            ComponentState.ENABLED -> true
            ComponentState.DISABLED -> false
        }

        /**
         * Component changes that switch the launcher to [target]: enable the target first, then
         * disable the others, so the app always has a launcher entry. Aliases already in the
         * wanted state are skipped (each change makes the launcher reload the app's entries).
         */
        fun switchPlan(target: AppIcon, state: (AppIcon) -> ComponentState): List<Pair<AppIcon, Boolean>> {
            val enable = if (isEnabled(target, state(target))) emptyList() else listOf(target to true)
            val disable = entries.filter { it != target && isEnabled(it, state(it)) }.map { it to false }
            return enable + disable
        }

        /** The change left to apply after the user picks [requested] while [current] is shown (null: none). */
        fun pendingAfterRequest(requested: AppIcon, current: AppIcon): AppIcon? =
            requested.takeIf { it != current }
    }
}

/** PackageManager's enabled setting for a component, reduced to what [AppIcon] needs. */
enum class ComponentState { DEFAULT, ENABLED, DISABLED }
