package run.freefall.android.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import run.freefall.android.R
import run.freefall.android.agent.ActivityEntry
import run.freefall.android.databinding.ItemActivityLogBinding

class ActivityLogAdapter : RecyclerView.Adapter<ActivityLogAdapter.VH>() {
    private var items: List<ActivityEntry> = emptyList()

    fun submit(newItems: List<ActivityEntry>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemActivityLogBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val entry = items[position]
        val ctx = holder.itemView.context
        holder.binding.txtLogTime.text = entry.time
        holder.binding.txtLogTag.text = entry.tag
        holder.binding.txtLogTag.setTextColor(
            ContextCompat.getColor(ctx, if (entry.isError) R.color.ff_danger else R.color.ff_accent)
        )
        holder.binding.txtLogMsg.text = entry.message
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemActivityLogBinding) : RecyclerView.ViewHolder(binding.root)
}
