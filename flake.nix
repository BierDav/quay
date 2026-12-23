{
  description = "Quay media server and Kotlin Multiplatform client development environment";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixpkgs-unstable";
  };

  outputs = { self, nixpkgs }:
    let
      systems = [ "aarch64-darwin" "x86_64-darwin" "aarch64-linux" "x86_64-linux" ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f nixpkgs.legacyPackages.${system});
    in
    {
      # The server and worker for a machine outside the cluster, such as the one
      # that converts to HEVC on its graphics chip (docs/design.md, "Conversion
      # to HEVC"). A change to go.mod needs a new vendorHash: build, and take the
      # one Nix names.
      packages = nixpkgs.lib.genAttrs [ "aarch64-linux" "x86_64-linux" ] (system:
        let
          pkgs = nixpkgs.legacyPackages.${system};
        in
        rec {
          default = server;
          server = pkgs.buildGoModule {
            pname = "quay-server";
            version = self.shortRev or "dirty";
            src = ./server;
            vendorHash = "sha256-+YXiM62b4nimS691ZddnJ0xuOJcnWwDKC1yi7JThWbw=";
            subPackages = [ "cmd/quay" ];
            env.CGO_ENABLED = 0;
            ldflags = [ "-s" "-w" "-X main.version=${self.shortRev or "dirty"}" ];
            # The tests need PostgreSQL and FFmpeg, and run in CI.
            doCheck = false;
            nativeBuildInputs = [ pkgs.makeWrapper ];
            postInstall = "wrapProgram $out/bin/quay --prefix PATH : ${nixpkgs.lib.makeBinPath [ pkgs.ffmpeg-headless ]}";
            meta.mainProgram = "quay";
          };
        });

      devShells = forAllSystems (pkgs: {
        default = pkgs.mkShell {
          packages = with pkgs; [
            go
            golangci-lint
            sqlc
            squawk
            postgresql_18
            gnumake
          ];
        };
      });
    };
}
