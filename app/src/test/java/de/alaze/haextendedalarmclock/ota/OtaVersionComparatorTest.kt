package de.alaze.haextendedalarmclock.ota

import de.alaze.haextendedalarmclock.model.ValidationUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtaVersionComparatorTest {

    @Test
    fun comparesSemverTagsAccurately() {
        assertTrue(OtaVersionComparator.isNewer("v1.0.6", "1.0.5"))
        assertTrue(OtaVersionComparator.isNewer("v1.0.10", "1.0.9"))
        assertTrue(OtaVersionComparator.isNewer("v1.1.0", "1.0.99"))
        assertTrue(OtaVersionComparator.isNewer("2.0.0", "1.9.9"))

        assertFalse(OtaVersionComparator.isNewer("v1.0.5", "1.0.5"))
        assertFalse(OtaVersionComparator.isNewer("1.0.4", "1.0.5"))
        assertFalse(OtaVersionComparator.isNewer("v1.0.5-debug", "1.0.5"))

        assertEquals("1.2.3", OtaVersionComparator.normalize("v1.2.3"))
    }

    @Test
    fun validatesGithubRepoIdentifiers() {
        assertTrue(ValidationUtils.isValidGithubRepo("NilsAla/ha-extendedAlarmclock"))
        assertTrue(ValidationUtils.isValidGithubRepo("user_1/repo.name-2"))
        assertFalse(ValidationUtils.isValidGithubRepo("https://github.com/NilsAla/repo"))
        assertFalse(ValidationUtils.isValidGithubRepo("onlyrepo"))
    }
}
