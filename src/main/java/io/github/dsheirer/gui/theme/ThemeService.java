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

package io.github.dsheirer.gui.theme;

import com.google.common.eventbus.Subscribe;
import io.github.dsheirer.eventbus.MyEventBus;
import io.github.dsheirer.preference.PreferenceType;
import io.github.dsheirer.preference.UserPreferences;
import javafx.application.Platform;
import javafx.scene.Scene;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Service for managing application theme and applying theme changes to scenes
 */
public class ThemeService
{
    private static final Logger mLog = LoggerFactory.getLogger(ThemeService.class);

    private UserPreferences mUserPreferences;
    private List<Scene> mManagedScenes;

    /**
     * Constructs the theme service
     * @param userPreferences to monitor for theme changes
     */
    public ThemeService(UserPreferences userPreferences)
    {
        mUserPreferences = userPreferences;
        mManagedScenes = new ArrayList<>();
        
        // Subscribe to preference changes
        MyEventBus.getGlobalEventBus().register(this);
        
        // Initialize any existing scenes with the current theme
        applyCurrentThemeToAllScenes();
    }

    /**
     * Register a scene to be managed by this service
     * The scene will automatically receive theme updates
     * @param scene the scene to manage
     */
    public void registerScene(Scene scene)
    {
        if(scene != null && !mManagedScenes.contains(scene))
        {
            mManagedScenes.add(scene);
            applyCurrentTheme(scene);
            mLog.debug("Registered scene for theme management");
        }
    }

    /**
     * Unregister a scene from theme management
     * @param scene the scene to unregister
     */
    public void unregisterScene(Scene scene)
    {
        mManagedScenes.remove(scene);
        mLog.debug("Unregistered scene from theme management");
    }

    /**
     * Apply the current theme to a specific scene
     * @param scene the scene to apply theme to
     */
    private void applyCurrentTheme(Scene scene)
    {
        if(scene != null)
        {
            boolean isDarkMode = mUserPreferences.getThemePreference().isDarkModeEnabled();
            ThemeManager.applyTheme(scene, isDarkMode);
        }
    }

    /**
     * Apply current theme to all managed scenes and the Swing application
     */
    private void applyCurrentThemeToAllScenes()
    {
        boolean isDarkMode = mUserPreferences.getThemePreference().isDarkModeEnabled();
        
        // Apply Swing theme to entire application
        ThemeManager.applyApplicationTheme(isDarkMode);
        
        // Apply JavaFX theme to all registered scenes
        for(Scene scene : mManagedScenes)
        {
            applyCurrentTheme(scene);
        }
    }

    /**
     * Handle preference update events
     */
    @Subscribe
    public void handlePreferenceUpdate(PreferenceType preferenceType)
    {
        if(preferenceType == PreferenceType.THEME)
        {
            // Apply theme change on JavaFX thread
            Platform.runLater(this::applyCurrentThemeToAllScenes);
            mLog.info("Theme preference changed, applying new theme");
        }
    }

    /**
     * Shutdown the service
     */
    public void shutdown()
    {
        MyEventBus.getGlobalEventBus().unregister(this);
        mManagedScenes.clear();
    }
}
