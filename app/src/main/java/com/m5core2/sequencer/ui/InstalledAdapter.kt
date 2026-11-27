package com.m5core2.sequencer.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.RoundedCornersTransformation
import com.google.android.material.button.MaterialButton
import com.m5core2.sequencer.R
import com.m5core2.sequencer.data.FormatUtils
import com.m5core2.sequencer.data.InstalledProgram

class InstalledAdapter(
    private val onUninstallClick: (InstalledProgram) -> Unit
) : RecyclerView.Adapter<InstalledAdapter.VH>() {

    private var items: List<InstalledProgram> = emptyList()
    private var controllerBusy: Boolean = false

    fun submitData(newItems: List<InstalledProgram>, isBusy: Boolean) {
        items = newItems
        controllerBusy = isBusy
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_installed_program, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]

        holder.tvTitle.text = item.name

        val metaParts = mutableListOf<String>()
        if (item.category.isNotBlank()) metaParts.add(item.category)
        if (item.totalDurationSec > 0) metaParts.add(FormatUtils.formatDuration(item.totalDurationSec))
        metaParts.add(item.fileName)
        holder.tvMeta.text = metaParts.joinToString(" · ")

        if (item.description.isNotBlank()) {
            holder.tvDesc.visibility = View.VISIBLE
            holder.tvDesc.text = item.description
        } else {
            holder.tvDesc.visibility = View.GONE
        }

        if (item.coverUrl.isNotBlank()) {
            holder.ivCover.scaleType = ImageView.ScaleType.CENTER_CROP
            holder.ivCover.load(item.coverUrl) {
                crossfade(true)
                placeholder(R.drawable.ic_music_note)
                error(R.drawable.ic_music_note)
                transformations(RoundedCornersTransformation(18f))
            }
        } else {
            holder.ivCover.scaleType = ImageView.ScaleType.CENTER_INSIDE
            holder.ivCover.setImageResource(R.drawable.ic_music_note)
        }

        holder.btnUninstall.isEnabled = !controllerBusy
        holder.btnUninstall.setOnClickListener {
            onUninstallClick(item)
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val ivCover: ImageView = view.findViewById(R.id.ivInstalledCover)
        val tvTitle: TextView = view.findViewById(R.id.tvInstalledTitle)
        val tvMeta: TextView = view.findViewById(R.id.tvInstalledMeta)
        val tvDesc: TextView = view.findViewById(R.id.tvInstalledDesc)
        val btnUninstall: MaterialButton = view.findViewById(R.id.btnUninstall)
    }
}
