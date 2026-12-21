/**
 * Framework-independent code shared by {@code gateway-service} and {@code admin-service}.
 *
 * <p>Code belongs here only when both services must behave <em>identically</em>; for example,
 * the admin service hashes newly generated API keys and the gateway hashes presented keys,
 * so a single shared hashing implementation prevents the two from ever drifting apart.
 *
 * <p>This module intentionally has no Spring dependency.
 */
package com.richasingh.apigateway.common;
