package io.github.bierdav.quay

import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import androidx.appfunctions.AppFunctionNotSupportedException
import androidx.appfunctions.AppFunctionPermissionRequiredException

/**
 * Why Quay couldn't do what an assistant asked. Android's error types are few, so the message starts with this name,
 * for a program to tell the cases apart, and goes on with a sentence for the model.
 */
internal enum class AssistantError(private val type: (String) -> AppFunctionException) {
    NOT_SIGNED_IN(::AppFunctionPermissionRequiredException),
    PROFILE_NOT_CHOSEN(::AppFunctionInvalidArgumentException),
    PROFILE_NOT_FOUND(::AppFunctionElementNotFoundException),
    SEVERAL_PROFILES(::AppFunctionInvalidArgumentException),
    PLAYING_FOR_ANOTHER(::AppFunctionInvalidArgumentException),
    STILL_STARTING(::AppFunctionNotSupportedException),
    TITLE_NOT_FOUND(::AppFunctionElementNotFoundException),
    SEVERAL_TITLES(::AppFunctionInvalidArgumentException),
    EPISODE_NOT_FOUND(::AppFunctionElementNotFoundException),
    SEASON_NEEDED(::AppFunctionInvalidArgumentException),
    NOT_A_SERIES(::AppFunctionInvalidArgumentException),
    NOT_PLAYABLE(::AppFunctionNotSupportedException),
    NOTHING_PLAYING(::AppFunctionElementNotFoundException),
    NOTHING_TO_CONTINUE(::AppFunctionElementNotFoundException),
    DEVICE_NOT_FOUND(::AppFunctionElementNotFoundException),
    SEVERAL_DEVICES(::AppFunctionInvalidArgumentException),
    DEVICE_UNREACHABLE(::AppFunctionNotSupportedException),
    CODE_NEEDED(::AppFunctionPermissionRequiredException),
    SERVER_UNREACHABLE(::AppFunctionNotSupportedException),
    INVALID_POSITION(::AppFunctionInvalidArgumentException),
    ;

    fun because(sentence: String, cause: Exception? = null): AppFunctionException =
        type("$name: $sentence").apply { cause?.let(::initCause) }
}
