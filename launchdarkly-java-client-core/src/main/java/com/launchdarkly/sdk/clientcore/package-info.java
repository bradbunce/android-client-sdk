/**
 * Implementation shared by the LaunchDarkly Android and Java client-side SDKs.
 * <p>
 * This package holds the client-side logic that does not depend on any platform: the Android SDK
 * and the Java client SDK each add their own platform layer and public API on top of it.
 * Applications should not use these types directly; they are not part of either SDK's public API
 * and may change without notice in any release.
 */
package com.launchdarkly.sdk.clientcore;
