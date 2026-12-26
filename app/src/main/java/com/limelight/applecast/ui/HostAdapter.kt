package com.limelight.applecast.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.limelight.R
import com.limelight.applecast.discovery.AppleCastHost
import com.limelight.applecast.discovery.RouteType

class HostAdapter(
    private val onHostClick: (AppleCastHost) -> Unit
) : ListAdapter<AppleCastHost, HostAdapter.HostViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HostViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_host, parent, false)
        return HostViewHolder(view)
    }

    override fun onBindViewHolder(holder: HostViewHolder, position: Int) {
        holder.bind(getItem(position), onHostClick)
    }

    class HostViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val txtName: TextView = itemView.findViewById(R.id.txtHostName)
        private val txtBadge: TextView = itemView.findViewById(R.id.txtRouteBadge)
        private val txtAddress: TextView = itemView.findViewById(R.id.txtHostAddress)
        private val txtMeta: TextView = itemView.findViewById(R.id.txtHostMeta)
        private val txtRtt: TextView = itemView.findViewById(R.id.txtRtt)
        private val txtClientState: TextView = itemView.findViewById(R.id.txtClientState)

        fun bind(host: AppleCastHost, onClick: (AppleCastHost) -> Unit) {
            val ctx = itemView.context
            txtName.text = host.name

            txtBadge.text = host.routeType.badgeLabel
            val badgeColor = when (host.routeType) {
                RouteType.LAN -> ContextCompat.getColor(ctx, R.color.accent_lan)
                RouteType.WIFI -> ContextCompat.getColor(ctx, R.color.accent_wifi)
                RouteType.VPN -> ContextCompat.getColor(ctx, R.color.accent_vpn)
                RouteType.MANUAL -> ContextCompat.getColor(ctx, R.color.accent_manual)
            }
            val bg = (txtBadge.background?.mutate() as? GradientDrawable)
            bg?.setColor(badgeColor)

            val altSuffix = if (host.alternateRouteCount > 0) {
                val routeNames = host.endpoints.map { it.routeType.badgeLabel }.distinct().joinToString(", ")
                " (+${host.alternateRouteCount} • $routeNames • แตะเลือก)"
            } else {
                ""
            }
            txtAddress.text = "${host.address}$altSuffix"

            val audioLabel = if (host.hasAudio) "PCM" else "No Audio"
            txtMeta.text = "${host.width}×${host.height} • ${host.fps} FPS • ${host.codec.uppercase()} • $audioLabel"

            txtRtt.text = "${host.rttMs} ms"
            val rttColor = when {
                host.rttMs <= 15 -> R.color.accent_lan
                host.rttMs <= 50 -> R.color.accent_wifi
                else -> R.color.accent_manual
            }
            txtRtt.setTextColor(ContextCompat.getColor(ctx, rttColor))

            txtClientState.text = if (host.activeClient) {
                ctx.getString(R.string.host_busy)
            } else {
                ctx.getString(R.string.host_ready)
            }

            itemView.setOnClickListener { onClick(host) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<AppleCastHost>() {
            override fun areItemsTheSame(oldItem: AppleCastHost, newItem: AppleCastHost): Boolean {
                return oldItem.id == newItem.id
            }

            override fun areContentsTheSame(oldItem: AppleCastHost, newItem: AppleCastHost): Boolean {
                return oldItem == newItem
            }
        }
    }
}
