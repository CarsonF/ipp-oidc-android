{
  description = "Development shell for PassPrint";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
  };

  outputs =
    { nixpkgs, ... }:
    let
      systems = [
        "x86_64-linux"
        "aarch64-linux"
        "aarch64-darwin"
      ];
      forAllSystems =
        f:
        nixpkgs.lib.genAttrs systems (
          system:
          f (
            import nixpkgs {
              inherit system;
              config = {
                allowUnfree = true;
                android_sdk.accept_license = true;
              };
              # Modern Android build-tools (35+) are 64-bit only; avoid i686-linux
              # dependency evaluations on hosts without i686-linux builders.
              overlays = nixpkgs.lib.optionals (system == "x86_64-linux") [
                (final: _: { pkgsi686Linux = final; })
              ];
            }
          )
        );
    in
    {
      devShells = forAllSystems (
        pkgs:
        let
          androidComposition = pkgs.androidenv.composeAndroidPackages {
            platformVersions = [ "36" ];
            buildToolsVersions = [ "35.0.0" ];
            includeEmulator = false;
            includeNDK = false;
            includeSystemImages = false;
          };
          androidSdk = androidComposition.androidsdk;
          androidHome = "${androidSdk}/libexec/android-sdk";
        in
        {
          default = pkgs.mkShell {
            packages = [
              pkgs.jdk21
              pkgs.gradle
              androidSdk
            ];

            JAVA_HOME = "${pkgs.jdk21.home}";
            ANDROID_HOME = androidHome;
            ANDROID_SDK_ROOT = androidHome;
            GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${androidHome}/build-tools/35.0.0/aapt2";
          };
        }
      );
    };
}
