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

package li.mercury.bigbrother.core.model

/** The maker of a [Chip], or the name it sells its chips under. */
enum class ChipMaker { SNAPDRAGON, DIMENSITY, EXYNOS, TENSOR }

/**
 * A processor an isolated app can be shown in place of the device's, by the
 * name the daemon gives it (`bbd/src/chip.rs`). The newest of a maker first;
 * [year] is that of the first phones with it.
 */
enum class Chip(val id: String, val maker: ChipMaker, val year: Int) {
    SNAPDRAGON_8_ELITE("sm8750", ChipMaker.SNAPDRAGON, 2024),
    SNAPDRAGON_8_GEN_3("sm8650", ChipMaker.SNAPDRAGON, 2023),
    SNAPDRAGON_865("sm8250", ChipMaker.SNAPDRAGON, 2020),
    SNAPDRAGON_835("msm8998", ChipMaker.SNAPDRAGON, 2017),
    DIMENSITY_9400_PLUS("mt6991", ChipMaker.DIMENSITY, 2025),
    DIMENSITY_9300("mt6989", ChipMaker.DIMENSITY, 2023),
    DIMENSITY_8100("mt6895", ChipMaker.DIMENSITY, 2022),
    EXYNOS_2200("s5e9925", ChipMaker.EXYNOS, 2022),
    EXYNOS_2100("s5e9840", ChipMaker.EXYNOS, 2021),
    TENSOR_G4("zumapro", ChipMaker.TENSOR, 2024),
    TENSOR_G2("gs201", ChipMaker.TENSOR, 2022),
    TENSOR_G1("gs101", ChipMaker.TENSOR, 2021),
    ;

    companion object {
        /** Shown unless another is chosen. */
        val DEFAULT = SNAPDRAGON_835

        fun fromId(id: String): Chip? = entries.firstOrNull { it.id == id }
    }
}
