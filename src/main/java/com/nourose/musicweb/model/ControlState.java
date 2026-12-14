package com.nourose.musicweb.model;

/**
 * Personalized control snapshot. It is built per connected client, so raw
 * client ids never leave the server (otherwise a listener could replay the
 * master's id and issue commands as them).
 */
public record ControlState(String role,
                           long serverNow,
                           boolean keyConfigured,
                           String masterLabel) {
}
