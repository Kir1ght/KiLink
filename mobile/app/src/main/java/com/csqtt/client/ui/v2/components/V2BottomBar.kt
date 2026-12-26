package com.csqtt.client.ui.v2.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.csqtt.client.R

enum class V2Tab(val title: String, val iconRes: Int) {
    Connection("Главная", R.drawable.ic_v2_house),
    Logs("Журнал", R.drawable.ic_v2_terminal),
    Deploy("Сервер", R.drawable.ic_v2_cloud),
    Routing("Правила", R.drawable.ic_v2_routing),
}

@Composable
fun V2BottomBar(selected: V2Tab, onSelect: (V2Tab) -> Unit, modifier: Modifier = Modifier,
                tabs: List<V2Tab> = V2Tab.entries) {
    NavigationBar(modifier.fillMaxWidth(), containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp, windowInsets = WindowInsets(0,0,0,0)) {
        for (tab in tabs) NavigationBarItem(selected = selected == tab, onClick = { onSelect(tab) },
            icon = { Icon(painterResource(tab.iconRes), null, Modifier.size(22.dp)) },
            label = { Text(tab.title, maxLines = 1, overflow = TextOverflow.Ellipsis) })
    }
}
