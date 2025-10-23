/*
 * *****************************************************************************
 * Copyright (C) 2014-2024 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 * ****************************************************************************
 */

package io.github.dsheirer.preference.theme;

import io.github.dsheirer.preference.Preference;
import io.github.dsheirer.preference.PreferenceType;
import io.github.dsheirer.sample.Listener;
import java.util.prefs.Preferences;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * User preferences for application theme (light/dark mode)
 */
public class ThemePreference extends Preference
{
    private static final Logger mLog = LoggerFactory.getLogger(ThemePreference.class);
    private Preferences mPreferences = Preferences.userNodeForPackage(ThemePreference.class);

    private static final String PREFERENCE_KEY_DARK_MODE = "theme.dark.mode";
    private static final boolean DEFAULT_DARK_MODE = false;

    private Boolean mDarkModeEnabled;

    /**
     * Constructs this preference with an update listener
     * @param updateListener to receive notifications whenever these preferences change
     */
    public ThemePreference(Listener<PreferenceType> updateListener)
    {
        super(updateListener);
    }

    @Override
    public PreferenceType getPreferenceType()
    {
        return PreferenceType.THEME;
    }

    /**
     * Indicates if dark mode is enabled
     */
    public boolean isDarkModeEnabled()
    {
        if(mDarkModeEnabled == null)
        {
            mDarkModeEnabled = mPreferences.getBoolean(PREFERENCE_KEY_DARK_MODE, DEFAULT_DARK_MODE);
        }

        return mDarkModeEnabled;
    }

    /**
     * Sets dark mode enabled state
     */
    public void setDarkModeEnabled(boolean enabled)
    {
        mDarkModeEnabled = enabled;
        mPreferences.putBoolean(PREFERENCE_KEY_DARK_MODE, enabled);
        notifyPreferenceUpdated();
    }
}
