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

import androidx.annotation.StringRes
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.ChipMaker

@get:StringRes
val ChipMaker.title: Int
    get() = when (this) {
        ChipMaker.SNAPDRAGON -> R.string.chip_maker_snapdragon
        ChipMaker.DIMENSITY -> R.string.chip_maker_dimensity
        ChipMaker.EXYNOS -> R.string.chip_maker_exynos
        ChipMaker.TENSOR -> R.string.chip_maker_tensor
    }

@get:StringRes
val Chip.title: Int
    get() = when (this) {
        Chip.SNAPDRAGON_8_ELITE -> R.string.chip_snapdragon_8_elite
        Chip.SNAPDRAGON_8_GEN_3 -> R.string.chip_snapdragon_8_gen_3
        Chip.SNAPDRAGON_865 -> R.string.chip_snapdragon_865
        Chip.SNAPDRAGON_835 -> R.string.chip_snapdragon_835
        Chip.DIMENSITY_9400_PLUS -> R.string.chip_dimensity_9400_plus
        Chip.DIMENSITY_9300 -> R.string.chip_dimensity_9300
        Chip.DIMENSITY_8100 -> R.string.chip_dimensity_8100
        Chip.EXYNOS_2200 -> R.string.chip_exynos_2200
        Chip.EXYNOS_2100 -> R.string.chip_exynos_2100
        Chip.TENSOR_G4 -> R.string.chip_tensor_g4
        Chip.TENSOR_G2 -> R.string.chip_tensor_g2
        Chip.TENSOR_G1 -> R.string.chip_tensor_g1
    }
