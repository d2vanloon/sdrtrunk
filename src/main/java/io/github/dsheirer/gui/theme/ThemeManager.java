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

import com.formdev.flatlaf.FlatDarkLaf;
import com.formdev.flatlaf.FlatLightLaf;
import javafx.scene.Scene;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.SwingUtilities;
import javax.swing.UIManager;

/**
 * Utility class for managing application themes (light/dark mode) for both Swing and JavaFX
 */
public class ThemeManager
{
    private static final Logger mLog = LoggerFactory.getLogger(ThemeManager.class);
    private static final String DARK_THEME_RESOURCE = "dark.css";
    private static final String LIGHT_THEME_RESOURCE = "light.css";

    /**
     * Apply the specified theme to the entire application (Swing and JavaFX)
     *
     * @param isDarkMode true for dark theme, false for light theme
     */
    public static void applyApplicationTheme(boolean isDarkMode)
    {
        // Apply Swing Look and Feel
        applySwingTheme(isDarkMode);
    }

    /**
     * Apply Swing Look and Feel theme
     *
     * @param isDarkMode true for dark theme, false for light theme
     */
    private static void applySwingTheme(boolean isDarkMode)
    {
        try
        {
            if(isDarkMode)
            {
                UIManager.setLookAndFeel(new FlatDarkLaf());
            }
            else
            {
                UIManager.setLookAndFeel(new FlatLightLaf());
            }
            
            // Update all existing Swing components
            SwingUtilities.invokeLater(() -> {
                java.awt.Window[] windows = java.awt.Window.getWindows();
                for(java.awt.Window window : windows)
                {
                    SwingUtilities.updateComponentTreeUI(window);
                }
            });
            
            mLog.info("Applied {} Swing theme (FlatLaf)", isDarkMode ? "dark" : "light");
        }
        catch(Exception e)
        {
            mLog.error("Failed to apply Swing theme", e);
        }
    }

    /**
     * Apply the specified theme to a JavaFX scene
     *
     * @param scene the scene to apply the theme to
     * @param isDarkMode true for dark theme, false for light theme
     */
    public static void applyTheme(Scene scene, boolean isDarkMode)
    {
        if(scene == null)
        {
            mLog.warn("Cannot apply theme to null scene");
            return;
        }

        // Remove any existing theme stylesheets
        scene.getStylesheets().removeAll(getThemeStylesheet(true), getThemeStylesheet(false));

        // Add the appropriate theme stylesheet
        String themeResource = isDarkMode ? DARK_THEME_RESOURCE : LIGHT_THEME_RESOURCE;
        String stylesheet = getThemeStylesheet(isDarkMode);

        if(stylesheet != null)
        {
            scene.getStylesheets().add(stylesheet);
            mLog.debug("Applied {} JavaFX theme to scene", isDarkMode ? "dark" : "light");
        }
        else
        {
            mLog.error("Failed to load JavaFX theme stylesheet: {}", themeResource);
        }
    }

    /**
     * Get the stylesheet resource URL for the specified theme
     *
     * @param isDarkMode true for dark theme, false for light theme
     * @return the stylesheet URL string or null if not found
     */
    private static String getThemeStylesheet(boolean isDarkMode)
    {
        String resource = isDarkMode ? DARK_THEME_RESOURCE : LIGHT_THEME_RESOURCE;

        try
        {
            // Load from classpath root where CSS files are located in src/main/resources/
            var resourceUrl = ThemeManager.class.getClassLoader().getResource(resource);
            if(resourceUrl != null)
            {
                String resourcePath = resourceUrl.toExternalForm();
                mLog.debug("Loaded theme stylesheet from: {}", resourcePath);
                return resourcePath;
            }
            else
            {
                mLog.error("Theme resource not found in classpath: {}", resource);
                return null;
            }
        }
        catch(Exception e)
        {
            mLog.error("Could not load theme resource: {}", resource, e);
            return null;
        }
    }
}
