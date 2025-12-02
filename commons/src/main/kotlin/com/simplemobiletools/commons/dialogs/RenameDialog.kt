package com.simplemobiletools.commons.dialogs

import android.view.LayoutInflater
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.tabs.TabLayoutMediator
import com.simplemobiletools.commons.R
import com.simplemobiletools.commons.activities.BaseSimpleActivity
import com.simplemobiletools.commons.adapters.RenameAdapter
import com.simplemobiletools.commons.databinding.DialogRenameBinding
import com.simplemobiletools.commons.extensions.*
import com.simplemobiletools.commons.helpers.RENAME_PATTERN
import com.simplemobiletools.commons.helpers.RENAME_SIMPLE
import com.simplemobiletools.commons.views.MyViewPager

class RenameDialog(
    val activity: BaseSimpleActivity,
    val paths: ArrayList<String>,
    val useMediaFileExtension: Boolean,
    val callback: () -> Unit
) {

    var dialog: AlertDialog? = null
    val view = DialogRenameBinding.inflate(LayoutInflater.from(activity), null, false)
    lateinit var tabsAdapter: RenameAdapter
    lateinit var viewPager: MyViewPager

    init {
        setupTabs()
        setupDialog()
    }

    private fun setupTabs() {
        view.apply {
            // Correct: binding reference
            viewPager = dialogTabViewPager

            tabsAdapter = RenameAdapter(activity, paths)
            viewPager.adapter = tabsAdapter

            // Correct: call on internal ViewPager2 via full reference
            this@RenameDialog.viewPager.viewPager.registerOnPageChangeCallback(
                object : ViewPager2.OnPageChangeCallback() {
                    override fun onPageSelected(position: Int) {
                        dialogTabLayout.getTabAt(position)?.select()
                    }
                }
            )

            // Restore last tab
            viewPager.currentItem = activity.baseConfig.lastRenameUsed

            // Correct TabLayoutMediator call
            TabLayoutMediator(
                dialogTabLayout,
                this@RenameDialog.viewPager.viewPager
            ) { tab, position ->
                tab.text = when (position) {
                    RENAME_SIMPLE -> root.context.getString(R.string.simple_renaming)
                    else -> root.context.getString(R.string.pattern_renaming)
                }
            }.attach()

            // Theme
            val textColor = root.context.getProperTextColor()
            dialogTabLayout.setTabTextColors(textColor, textColor)
            dialogTabLayout.setSelectedTabIndicatorColor(root.context.getProperPrimaryColor())
        }
    }

    private fun setupDialog() {
        activity.getAlertDialogBuilder()
            .setPositiveButton(R.string.ok, null)
            .setNegativeButton(R.string.cancel) { _, _ -> dismissDialog() }
            .apply {
                activity.setupDialogStuff(view.root, this) { alertDialog ->
                    dialog = alertDialog
                    alertDialog.window?.clearFlags(
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                    )

                    alertDialog.getButton(AlertDialog.BUTTON_POSITIVE)
                        .setOnClickListener {
                            tabsAdapter.dialogConfirmed(
                                useMediaFileExtension,
                                viewPager.currentItem
                            ) { success ->
                                dismissDialog()
                                if (success) {
                                    activity.baseConfig.lastRenameUsed = viewPager.currentItem
                                    callback()
                                }
                            }
                        }
                }
            }
    }

    private fun dismissDialog() {
        dialog?.dismiss()
    }
}
