package com.precorderone.ui

import android.view.LayoutInflater
import android.view.View
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.precorderone.R

/**
 * Fills the group with one chip per option (value to label), [selected] checked. [onSelect] gets the value of the
 * chip the user picks.
 */
internal fun ChipGroup.fillChoices(
    inflater: LayoutInflater,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit
) {
    setOnCheckedStateChangeListener(null)
    removeAllViews()
    options.forEach { (value, label) ->
        val chip = inflater.inflate(R.layout.item_choice_chip, this, false) as Chip
        chip.id = View.generateViewId()
        chip.text = label
        chip.tag = value
        chip.isChecked = value == selected
        addView(chip)
    }
    setOnCheckedStateChangeListener { group, checkedIds ->
        val chip = checkedIds.firstOrNull()?.let { group.findViewById<Chip>(it) } ?: return@setOnCheckedStateChangeListener
        onSelect(chip.tag as String)
    }
}
