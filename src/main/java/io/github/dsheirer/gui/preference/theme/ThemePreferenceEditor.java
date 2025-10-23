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

package io.github.dsheirer.gui.preference.theme;

import io.github.dsheirer.preference.UserPreferences;
import io.github.dsheirer.preference.theme.ThemePreference;
import javafx.beans.value.ChangeListener;
import javafx.beans.value.ObservableValue;
import javafx.geometry.Insets;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;

/**
 * Preference editor for theme settings (light/dark mode)
 */
public class ThemePreferenceEditor extends HBox
{
    private ThemePreference mThemePreference;
    private GridPane mEditorPane;
    private CheckBox mDarkModeCheckBox;

    /**
     * Constructs a theme preference editor
     *
     * @param userPreferences to edit
     */
    public ThemePreferenceEditor(UserPreferences userPreferences)
    {
        mThemePreference = userPreferences.getThemePreference();
        HBox.setHgrow(getEditorPane(), Priority.ALWAYS);
        getChildren().add(getEditorPane());
    }

    /**
     * Gets the editor pane
     */
    private GridPane getEditorPane()
    {
        if(mEditorPane == null)
        {
            mEditorPane = new GridPane();
            mEditorPane.setPadding(new Insets(10, 10, 10, 10));
            mEditorPane.setHgap(10);
            mEditorPane.setVgap(10);

            Label darkModeLabel = new Label("Dark Mode:");
            mEditorPane.add(darkModeLabel, 0, 0);
            mEditorPane.add(getDarkModeCheckBox(), 1, 0);

            Label descriptionLabel = new Label("Enable dark mode for the entire application interface.");
            descriptionLabel.setWrapText(true);
            descriptionLabel.setStyle("-fx-font-size: 10px; -fx-text-fill: gray;");
            mEditorPane.add(descriptionLabel, 0, 1, 2, 1);
        }

        return mEditorPane;
    }

    /**
     * Gets the dark mode checkbox
     */
    private CheckBox getDarkModeCheckBox()
    {
        if(mDarkModeCheckBox == null)
        {
            mDarkModeCheckBox = new CheckBox();
            mDarkModeCheckBox.setSelected(mThemePreference.isDarkModeEnabled());
            mDarkModeCheckBox.selectedProperty().addListener(new ChangeListener<Boolean>()
            {
                @Override
                public void changed(ObservableValue<? extends Boolean> observable, Boolean oldValue, Boolean newValue)
                {
                    mThemePreference.setDarkModeEnabled(newValue);
                }
            });
        }

        return mDarkModeCheckBox;
    }
}
