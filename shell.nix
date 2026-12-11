# Build shell for this repo: JDK 21 + a composed Android SDK
# (platforms 35/36/37, build-tools 35.0.0/36.0.0), matching the
# the build host's system Android module. Usage:
#
#   nix-shell --run './gradlew :app:assembleDebug'
#   nix-shell --run './gradlew :app:testDebugUnitTest'
#
# APK out: app/build/outputs/apk/debug/app-debug.apk
let
  nixpkgs = builtins.fetchTarball {
    url = "https://github.com/NixOS/nixpkgs/archive/b1b875982b17dabde9b4a37f3e229e74913e6db3.tar.gz";
  };
  pkgs = import nixpkgs {
    system = "x86_64-linux";
    config = {
      allowUnfree = true;
      android_sdk.accept_license = true;
    };
  };
  androidComposition = pkgs.androidenv.composeAndroidPackages {
    platformToolsVersion = "36.0.0";
    buildToolsVersions = [ "35.0.0" "36.0.0" ];
    platformVersions = [ "35" "36" "37" ];
    includeEmulator = false;
    includeSystemImages = false;
    includeSources = false;
    includeNDK = false;
  };
in
pkgs.mkShell {
  buildInputs = [
    pkgs.temurin-bin-21
    pkgs.gradle
    pkgs.kotlin
    androidComposition.androidsdk
  ];
  JAVA_HOME = "${pkgs.temurin-bin-21}";
  ANDROID_HOME = "${androidComposition.androidsdk}/libexec/android-sdk";
  ANDROID_SDK_ROOT = "${androidComposition.androidsdk}/libexec/android-sdk";
  # Debug keystore lives here: it must persist across wipes or upgrades
  # of debug-signed APKs start failing with signature mismatches.
  shellHook = ''
    export ANDROID_USER_HOME="$HOME/.android"
  '';
}
