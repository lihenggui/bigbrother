/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.core.ui

/**
 * How much a kind of data says about the device's owner, most first: the
 * order the app list ranks apps in. Unlike [DataCategory], which groups
 * data by what it is, a tier says what it can be used for.
 */
enum class Tier {
    /** The owner's content, communication, whereabouts and what they do. */
    PERSONAL,

    /**
     * What recognizes the device over time or profiles its owner:
     * identifiers, the apps installed and running, the local network and
     * nearby devices.
     */
    TRACKING,

    /** Checks of the device itself: root, emulators, debugging tools, files that give them away. */
    ENVIRONMENT,

    /** What every device of a model shares, or that says next to nothing about its owner. */
    DEVICE,
}
