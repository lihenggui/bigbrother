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

package li.mercury.bigbrother.feature.settings.impl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FeatureLabelTest {
    @Test
    fun givenKnownCoverageIds_whenMappedToLabels_thenEachHasStringResource() {
        assertEquals(R.string.feature_files, featureLabel("opens"))
        assertEquals(R.string.feature_access, featureLabel("access"))
        assertEquals(R.string.feature_sandbox, featureLabel("sandbox"))
        assertEquals(R.string.feature_net_names, featureLabel("net_names"))
        assertEquals(R.string.feature_net_traffic, featureLabel("net_traffic"))
    }

    @Test
    fun givenUnknownCoverageId_whenMappedToLabel_thenReturnsNull() {
        assertNull(featureLabel("unknown_probe"))
    }
}
