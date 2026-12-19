package io.github.libxposed.service;

interface IHotReloadCallback {
    oneway void onHotReloadResult(int status, String message) = 1;
}
