package com.example.divide

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.divide.data.ExpenseDatabase
import com.example.divide.data.LocalRepository
import com.example.divide.sync.WebRtcManager
import com.example.divide.ui.AddExpenseScreen
import com.example.divide.ui.MainScreen
import com.example.divide.ui.ProfileScreen
import com.example.divide.ui.SyncViewModel
import com.example.divide.ui.TripSetupScreen
import com.example.divide.ui.theme.DivideTheme
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.ValueEventListener

/**
 * The main activity of the application.
 */
class MainActivity : ComponentActivity() {

    private val syncViewModel: SyncViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WebRtcManager.initialize(this)

        FirebaseAuth.getInstance()
            .signInAnonymously()
            .addOnSuccessListener { result ->
                println("UID: ${result.user?.uid}")
                println("REACHED DATABASE SECTION")

                val signalRef = FirebaseDatabase.getInstance(
                    "https://divide-dac14-default-rtdb.asia-southeast1.firebasedatabase.app"
                ).getReference("signals/phoneB/message")

                // 1. Write signal for phone B
                signalRef.setValue("Hello from A")
                    .addOnSuccessListener { println("WRITE OK") }
                    .addOnFailureListener { e -> println("WRITE FAILED: ${e.message}") }

                // 2. Listen for the value
                signalRef.addValueEventListener(object : ValueEventListener {
                    override fun onDataChange(snapshot: DataSnapshot) {
                        val message = snapshot.getValue(String::class.java)
                        println("SIGNAL RECEIVED: $message")
                    }

                    override fun onCancelled(error: DatabaseError) {
                        println("SIGNAL ERROR: ${error.message}")
                    }
                })

                // Auto connect WebRTC if a session was previously saved
                syncViewModel.autoConnectWebRtcIfSaved()
            }
            .addOnFailureListener { error ->
                println("Auth failed: ${error.message}")
            }

        // Initialize the database and repository
        val database = ExpenseDatabase.getDatabase(this)
        LocalRepository.initialize(this, database.expenseDao())

        // Register lifecycle observer for auto-reconnection on app foreground return
        this.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                syncViewModel.autoConnectWebRtcIfSaved()
            }
        })

        enableEdgeToEdge()
        setContent {
            DivideTheme {
                DivideApp(syncViewModel)
            }
        }
    }
}

/**
 * Root Composable for the app's navigation graph.
 */
@Composable
fun DivideApp(syncViewModel: SyncViewModel) {
    val navController = rememberNavController()

    NavHost(navController = navController, startDestination = "main") {
        // Main Screen: Summary of all trips
        composable("main") {
            MainScreen(
                syncViewModel = syncViewModel,
                onCreateTrip = { navController.navigate("setup_trip") },
                onTripClick = { tripId -> navController.navigate("add_expense/$tripId") },
                onProfileClick = { navController.navigate("profile") }
            )
        }

        // Profile Screen
        composable("profile") {
            ProfileScreen(onBack = { navController.popBackStack() })
        }

        // Trip Setup Screen (previously Create Event)
        composable(
            route = "setup_trip?tripId={tripId}",
            arguments = listOf(navArgument("tripId") {
                type = NavType.StringType
                nullable = true
                defaultValue = null
            })
        ) { backStackEntry ->
            val tripId = backStackEntry.arguments?.getString("tripId")
            TripSetupScreen(
                tripId = tripId,
                syncViewModel = syncViewModel,
                onSaveAndAddExpense = { id ->
                    navController.navigate("add_expense/$id") {
                        popUpTo("main") { saveState = true }
                    }
                },
                onBack = { navController.popBackStack() }
            )
        }

        // Add Expense Screen: Dashboard for a specific trip
        composable(
            route = "add_expense/{tripId}",
            arguments = listOf(navArgument("tripId") { type = NavType.StringType })
        ) { backStackEntry ->
            val tripId = backStackEntry.arguments?.getString("tripId") ?: return@composable
            AddExpenseScreen(
                tripId = tripId,
                syncViewModel = syncViewModel,
                onBack = { navController.popBackStack() }
            )
        }
    }
}
