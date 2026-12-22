package com.dsa.test05

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView

class FolderAdapter(
private val onClick: (TripFolder) -> Unit,
private val onLongClick: (TripFolder) -> Unit
) : RecyclerView.Adapter<FolderAdapter.FolderViewHolder>() {

private var items: List<TripFolder> = emptyList()
private var counts: Map<String, Int> = emptyMap()
private var selectedId: String? = null

fun submitList(folders: List<TripFolder>, counts: Map<String, Int>, selectedId: String?) {
    this.items = folders
    this.counts = counts
    this.selectedId = selectedId
    notifyDataSetChanged()
}

override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FolderViewHolder {
    val view = LayoutInflater.from(parent.context).inflate(R.layout.item_folder, parent, false)
    return FolderViewHolder("여행 동영상 정리" 앱을 구현했습니다. 여행 폴더 관리, 유튜브 일부공개 링크 파싱 및 썸네일 로딩, 공유 인텐트 수신, 검색/정렬, 외부 공유 및 JSON 백업/복원, 그리고 `WindowInsets(systemBars + ime)` 적용을 포함합니다.
