package com.screentext.scanner.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.screentext.scanner.databinding.ItemScanFileBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ScanFileAdapter(
    private val onPreview: (File) -> Unit,
    private val onCopy: (File) -> Unit,
    private val onShare: (File) -> Unit,
    private val onDelete: (File) -> Unit
) : RecyclerView.Adapter<ScanFileAdapter.ViewHolder>() {

    private val items = mutableListOf<File>()
    private val dateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault())

    fun submitList(files: List<File>) {
        items.clear()
        items.addAll(files)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemScanFileBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(
        private val binding: ItemScanFileBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(file: File) {
            binding.tvFileName.text = file.name
            val kb = String.format(Locale.US, "%.1f KB", file.length() / 1024.0)
            val time = dateFormat.format(Date(file.lastModified()))
            binding.tvFileMeta.text = "$time • $kb"

            binding.root.setOnClickListener { onPreview(file) }
            binding.btnCopy.setOnClickListener { onCopy(file) }
            binding.btnShare.setOnClickListener { onShare(file) }
            binding.btnDelete.setOnClickListener { onDelete(file) }
        }
    }
}
