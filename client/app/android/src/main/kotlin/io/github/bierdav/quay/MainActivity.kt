package io.github.bierdav.quay

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import quay.ui.shared.QuayApp
import quay.ui.shared.home.HomeViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val libraryRepository = (application as QuayApplication).profileHost.libraryRepository
        setContent {
            val homeViewModel: HomeViewModel = viewModel { HomeViewModel(libraryRepository) }
            QuayApp(homeViewModel = homeViewModel)
        }
    }
}
