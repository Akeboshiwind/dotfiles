# Dotfiles

Babashka-based dotfile manager. Installs packages and symlinks config files via a declarative manifest.

## Philosophy

- A folder for each application
- Loose coupling between applications
- Be declarative
- Use the application's native config files
- Split config into multiple files where possible
- Comment liberally
- Use application defaults most of the time

## Setup

1. Create macOS account and sign into Mac App Store (so [mas](https://github.com/mas-cli/mas) works)
2. Clone this repo to `~/dotfiles`
3. Install prerequisites: [Homebrew](https://brew.sh), then `brew install temurin borkdude/brew/babashka git-crypt`
4. Unlock secrets with the symmetric key — the repo has no GPG users, so a bare `git-crypt unlock` fails:
   ```sh
   git-crypt unlock /path/to/dotfiles.key   # export one from an unlocked clone: git-crypt export-key <path>
   ```
   `syn --apply` then points the git-crypt filters at the shared key so git worktrees can use it; `unlock` resets them, so re-run `syn --apply` after any later unlock.
5. Run `~/dotfiles/cfg/bin/bin/syn`

## Usage

```bash
syn              # Run all actions
syn :pkg/brew    # Only brew packages
syn :fs/symlink  # Only symlinks
syn --dry-run    # Preview without executing
```

## Structure

```
├── manifest.edn        # Main manifest
├── secrets.edn         # Encrypted secrets (git-crypt)
├── bb.edn              # Babashka config
├── src/                # Installer code
└── cfg/                # Dotfile configs
    └── <app>/
        ├── manifest.edn    # Package/symlink definitions
        └── .config/    # Actual config files to symlink
```

## Manifest

`manifest.edn` has a `:plan` key containing entries to process:

```clojure
{:plan [:ghostty                           ; keyword -> cfg/ghostty/manifest.edn
        "cfg/custom/config.edn"            ; string -> explicit path
        {:pkg/brew {:ripgrep {}}}]}        ; map -> inline actions
```

## Actions

### Package Managers

| Action | Description | Options |
|--------|-------------|---------|
| `:pkg/brew` | Homebrew packages | `:head`, `:cask` |
| `:pkg/mise` | mise version manager; the global config is kept to exactly the `:global` versions | `:global` (one version, selected with `mise use --global`), `:install` (a set of versions, installed only); at least one |
| `:pkg/mas` | Mac App Store | `{app-id app-name}` |
| `:pkg/bbin` | Babashka binaries | `:url`, `:local`, `:as`, `:git/tag`, `:git/sha`, `:main-opts` |
| `:pkg/npm` | npm global packages | - |
| `:pkg/script` | Run shell scripts | `:path` or `:src` |

```clojure
{:pkg/brew {:ripgrep {}
            :neovim {:head true}
            :rectangle {:cask true}}
 :pkg/mise {:node {:global "22"}
            :java {:global "25" :install #{"21"}}}
 :pkg/mas {1475387142 "Tailscale"}
 :pkg/bbin {:neil {:url "https://github.com/babashka/neil"}}}
```

### Filesystem

| Action | Description |
|--------|-------------|
| `:fs/symlink` | Symlink individual files |
| `:fs/symlink-folder` | Symlink all files in a folder recursively |

```clojure
{:fs/symlink {"~/.gitconfig" "./gitconfig"}
 :fs/symlink-folder {"~/.config/nvim" "./.config/nvim"}}
```

### macOS

| Action | Description | Options |
|--------|-------------|---------|
| `:osx/defaults` | macOS defaults | `:domain`, `:settings` or `:key`/`:value` |
| `:osx/shells` | Shell paths listed in `/etc/shells` (appends with `sudo`) | - |
| `:osx/login-shell` | The user's login shell (`chsh -s`, which prompts for the password; the shell must be in `/etc/shells`). At most one may be declared | - |
| `:brew/service` | Homebrew services | `:restart`, `:sudo` |

```clojure
{:osx/defaults {:dock {:domain "com.apple.dock"
                       :settings {:autohide true
                                  :tilesize 48}}}
 :osx/shells {"/opt/homebrew/bin/fish" {}}
 :osx/login-shell {"/opt/homebrew/bin/fish" {:dep/requires #{[:osx/shells "/opt/homebrew/bin/fish"]}}}
 :brew/service {:postgresql {:restart true}}}
```

### Claude Code

| Action | Description | Options |
|--------|-------------|---------|
| `:claude/marketplace` | Add plugin marketplaces | `:source` |
| `:claude/plugin` | Install plugins | - |
| `:claude/mcp` | Add MCP servers | `:command`, `:args`, `:env`, `:scope` |

```clojure
{:claude/marketplace {:my-marketplace {:source "user/repo"}}
 :claude/plugin {:some-plugin {}}
 :claude/mcp {:my-server {:command "npx"
                          :args ["-y" "some-mcp-server"]
                          :env {:API_KEY #secret :my-api-key}}}}
```

## Dependencies

Actions can declare dependencies using `:dep/provides` and `:dep/requires`:

```clojure
;; In bootstrap: mise installation provides :pkg/mise capability
{:pkg/brew {:mise {:dep/provides #{:pkg/mise}}}}

;; Later: node installation requires mise to be installed first
{:pkg/mise {:node {:global "22"
                   :dep/requires #{:pkg/mise}}}}

;; Depend on a specific action (not just capability)
{:claude/mcp {:my-server {:dep/requires #{[:pkg/brew :claude-code]
                                          [:pkg/mise :node]}}}}
```

Actions are executed in topological order based on dependencies.

## Secrets

Sensitive values live in `secrets.edn` (encrypted with [git-crypt](https://github.com/AGWA/git-crypt)):

```clojure
;; secrets.edn
{:github-token "ghp_xxx"
 :api-key "sk-xxx"}
```

Reference secrets in config with the `#secret` reader tag:

```clojure
{:claude/mcp {:server {:env {:API_KEY #secret :api-key}}}}
```

To disable a secret without removing it:

```clojure
{:api-key :secret/disabled}
```

## Secret scanning

`syn --apply` installs [betterleaks](https://github.com/betterleaks/betterleaks) and sets `core.hooksPath` to `hooks/`, so `hooks/pre-commit` scans every staged change and blocks the commit on a finding.
Rules live in `.betterleaks.toml`: the defaults, plus Tailscale keys and credentials in JSON `Authorization` headers.
`secrets.edn` is exempt, since git-crypt shows its plaintext to scanners.
Bypassing the hook with `--no-verify` is backstopped by GitHub push protection for provider tokens only.

To scan the whole history once:

```bash
betterleaks git --no-banner --redact --config .betterleaks.toml .
```

## Tools

The `tools/` directory contains local Babashka tools installed via bbin:

| Tool | Description |
|------|-------------|
| `hello` | Template/example tool |

Tools are installed with `:local` in manifest.edn:

```clojure
{:pkg/bbin {:hello {:local "./tools/hello"}}}
```

### Creating a new tool

1. Copy `tools/hello` to `tools/mytool`
2. Rename namespace in `src/hello/main.clj` to `mytool.main`
3. Update `bb.edn` with the new main namespace
4. Add to manifest: `{:pkg/bbin {:mytool {:local "./tools/mytool"}}}`
5. Run `syn :pkg/bbin`

## Updating after config change

```bash
syn
```
