package com.m5core2.sequencer.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.RoundedCornersTransformation
import com.google.android.material.button.MaterialButton
import com.m5core2.sequencer.R
import com.m5core2.sequencer.data.CatalogProgram
import com.m5core2.sequencer.data.FormatUtils

class ProgramAdapter(
    private val onInstallClick: (CatalogProgram, Boolean) -> Unit
) : RecyclerView.Adapter<ProgramAdapter.VH>() {

    private var items: List<CatalogProgram> = emptyList()
    private var installedFilesLower: Set<String> = emptySet()
    private var controllerBusy: Boolean = false
    private var activeTaskFileLower: String = ""

    fun submitData(
        newItems: List<CatalogProgram>,
        installedSet: Set<String>,
        isBusy: Boolean,
        activeFileName: String
    ) {
        items = newItems
        installedFilesLower = installedSet
        controllerBusy = isBusy
        activeTaskFileLower = activeFileName.lowercase()
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_catalog_program, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val ctx = holder.itemView.context
        val isInstalled = installedFilesLower.contains(item.fileName.lowercase())
        val isCurrentBusy = controllerBusy && activeTaskFileLower == item.fileName.lowercase()

        holder.tvTitle.text = item.name
        holder.tvInstalledBadge.visibility = if (isInstalled) View.VISIBLE else View.GONE

        val catLabel = item.category.ifBlank { ctx.getString(R.string.uncategorized) }
        holder.tvCategory.text = catLabel

        val metaParts = mutableListOf<String>()
        if (item.totalDurationSec > 0) metaParts.add(FormatUtils.formatDuration(item.totalDurationSec))
        val sizeStr = FormatUtils.formatSizeMb(item.totalAudioBytes)
        if (sizeStr.isNotEmpty()) metaParts.add(sizeStr)
        holder.tvMeta.text = metaParts.joinToString(" · ")

        if (item.description.isNotBlank()) {
            holder.tvDescription.visibility = View.VISIBLE
            holder.tvDescription.text = item.description
        } else {
            holder.tvDescription.visibility = View.GONE
        }

        if (item.coverUrl.isNotBlank()) {
            holder.ivCover.scaleType = ImageView.ScaleType.CENTER_CROP
            holder.ivCover.load(item.coverUrl) {
                crossfade(true)
                placeholder(R.drawable.ic_music_note)
                error(R.drawable.ic_music_note)
                transformations(RoundedCornersTransformation(20f))
            }
        } else {
            holder.ivCover.scaleType = ImageView.ScaleType.CENTER_INSIDE
            holder.ivCover.setImageResource(R.drawable.ic_music_note)
        }

        holder.btnAction.isEnabled = !controllerBusy
        if (isCurrentBusy) {
            holder.btnAction.text = "Установка..."
            holder.btnAction.setBackgroundColor(ContextCompat.getColor(ctx, R.color.border_subtle))
        } else if (isInstalled) {
            holder.btnAction.text = ctx.getString(R.string.btn_reinstall)
            holder.btnAction.setBackgroundColor(ContextCompat.getColor(ctx, R.color.surface_panel_alt))
        } else {
            holder.btnAction.text = ctx.getString(R.string.btn_install)
            holder.btnAction.setBackgroundColor(ContextCompat.getColor(ctx, R.color.accent_emerald_dark))
        }

        holder.btnAction.setOnClickListener {
            onInstallClick(item, isInstalled)
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val ivCover: ImageView = view.findViewById(R.id.ivCover)
        val tvTitle: TextView = view.findViewById(R.id.tvTitle)
        val tvInstalledBadge: TextView = view.findViewById(R.id.tvInstalledBadge)
        val tvCategory: TextView = view.findViewById(R.id.tvCategory)
        val tvMeta: TextView = view.findViewById(R.id.tvMeta)
        val tvDescription: TextView = view.findViewById(R.id.tvDescription)
        val btnAction: MaterialButton = view.findViewById(R.id.btnAction)
    }
}
