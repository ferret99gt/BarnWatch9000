package com.barnwatch9000;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AppVersionTest
{
    @Test
    void currentReleaseVersionIsDisplayed()
    {
        assertEquals(System.getProperty("app.version"), AppVersion.CURRENT);
        assertEquals("Barn Watch 9000 " + AppVersion.CURRENT, AppVersion.displayName());
    }
}
