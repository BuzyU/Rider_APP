package com.ridervoice.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.auth.FirebaseAuth
import com.ridervoice.models.Friend
import com.ridervoice.models.SendInviteRequest
import com.ridervoice.network.ApiService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class InviteFriendsViewModel @Inject constructor(
    private val apiService: ApiService
) : ViewModel() {

    private val _friends = MutableStateFlow<List<Friend>>(emptyList())
    val friends: StateFlow<List<Friend>> = _friends.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    private val _invitedIds = MutableStateFlow<Set<String>>(emptySet())
    val invitedIds: StateFlow<Set<String>> = _invitedIds.asStateFlow()

    private val _sendingIds = MutableStateFlow<Set<String>>(emptySet())
    val sendingIds: StateFlow<Set<String>> = _sendingIds.asStateFlow()

    fun loadFriends() {
        val userId = FirebaseAuth.getInstance().currentUser?.uid ?: return
        viewModelScope.launch {
            _isLoading.value = true
            try {
                val response = apiService.getFriendsList(userId)
                if (response.isSuccessful) {
                    _friends.value = response.body() ?: emptyList()
                } else {
                    _error.value = "Failed to load friends"
                }
            } catch (e: Exception) {
                _error.value = e.message
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun sendInvite(roomId: String, friendId: String) {
        if (_invitedIds.value.contains(friendId) || _sendingIds.value.contains(friendId)) return
        _sendingIds.value = _sendingIds.value + friendId
        viewModelScope.launch {
            try {
                val req = SendInviteRequest(
                    roomId = roomId,
                    inviteeId = friendId
                )
                val response = apiService.sendRideInvite(req)
                if (response.isSuccessful || response.code() == 409) {
                    // Only mark invited after API confirms success (or already a member)
                    _invitedIds.value = _invitedIds.value + friendId
                } else {
                    _error.value = "Failed to send invite (${response.code()})"
                }
            } catch (e: Exception) {
                _error.value = "Failed to send invite: ${e.message}"
            } finally {
                _sendingIds.value = _sendingIds.value - friendId
            }
        }
    }

    fun addFriend(handle: String, onComplete: () -> Unit = {}) {
        val cleanHandle = handle.trim().removePrefix("@")
        if (cleanHandle.isBlank()) return
        viewModelScope.launch {
            try {
                val req = com.ridervoice.models.FriendRequest(handle = cleanHandle)
                val response = apiService.sendFriendRequest(req)
                if (response.isSuccessful) {
                    loadFriends()
                    onComplete()
                } else {
                    _error.value = "Failed to add squad rider"
                }
            } catch (e: Exception) {
                _error.value = e.message ?: "Network error"
            }
        }
    }

    fun clearError() {
        _error.value = null
    }
}
