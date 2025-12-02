package com.simplemobiletools.commons.adapters

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.simplemobiletools.commons.activities.BaseSimpleActivity
import com.simplemobiletools.commons.databinding.TabRenamePatternBinding
import com.simplemobiletools.commons.databinding.TabRenameSimpleBinding
import com.simplemobiletools.commons.helpers.RENAME_PATTERN
import com.simplemobiletools.commons.helpers.RENAME_SIMPLE
import com.simplemobiletools.commons.interfaces.RenameTab

class RenameAdapter(val activity: BaseSimpleActivity, val paths: ArrayList<String>) :
    RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val tabs = HashMap<Int, RenameTab>()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(activity)

        return when (viewType) {
            RENAME_SIMPLE -> {
                val binding = TabRenameSimpleBinding.inflate(inflater, parent, false)
                SimpleViewHolder(binding)
            }
            else -> {
                val binding = TabRenamePatternBinding.inflate(inflater, parent, false)
                PatternViewHolder(binding)
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val renameTab = when (holder) {
            is SimpleViewHolder -> holder.binding.root as RenameTab
            is PatternViewHolder -> holder.binding.root as RenameTab
            else -> throw IllegalStateException("Unknown ViewHolder type")
        }

        tabs[position] = renameTab
        renameTab.initTab(activity, paths)
    }

    override fun getItemCount() = 2

    override fun getItemViewType(position: Int): Int = when (position) {
        0 -> RENAME_SIMPLE
        1 -> RENAME_PATTERN
        else -> throw RuntimeException("Only 2 tabs allowed")
    }

    fun dialogConfirmed(useMediaFileExtension: Boolean, position: Int, callback: (Boolean) -> Unit) {
        tabs[position]?.dialogConfirmed(useMediaFileExtension, callback)
    }

    class SimpleViewHolder(val binding: TabRenameSimpleBinding) :
        RecyclerView.ViewHolder(binding.root)

    class PatternViewHolder(val binding: TabRenamePatternBinding) :
        RecyclerView.ViewHolder(binding.root)
}
