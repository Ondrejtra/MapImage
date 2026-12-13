# MapImage
A useful plugin for utility/moderation purposes that allows you to create maps from any image URL or image file.

By default, the server downloads every image again on each startup, so it needs internet access and the image URLs must stay reachable, however, this can be configured.

## Usage
- `/mapimage create <url> [size] [alias]` downloads the image from the URL, turns it into maps and gives them to you. Has to start with http:// or https://.
- `/mapimage local <filename> [size] [alias]` does the same with an image file placed in the plugin's data folder.
    - `size` is in HxW format, so 2x4 would generate a map matrix 2 high and 4 wide in maps (default 1x1). The maps start from top left and go left to right on each row until bottom right.
    - `alias` is the name the image is stored under. If left out, it is taken from the image name (with a `-2`, `-3`, ... suffix if that name is taken). Allowed characters are letters, digits, `_` and `-`. Aliases are always lowercase.
- `/mapimage get <alias>` gives you the maps of an existing image.
- `/mapimage list [page]` lists all images by alias.
- `/mapimage delete <alias>` deletes an image you created; players with `mapimage.delete.others` can delete any image.
- `/mapimage refresh <alias>` downloads (or re-reads) an image you created again and updates its maps; players with `mapimage.refresh.others` can refresh any image.
- `/mapimage refresh-all` downloads (or re-reads) all images, requires `mapimage.refresh.others`.

Images are stored in `images.json` in the plugin's data folder. Maps created by version <=2.0 (stored in `config.yml`) are migrated automatically on the first start.

## Permissions
All permissions default to OPs. A permission plugin is required for finer control.
- `mapimage.use`: grants `mapimage.get`, `mapimage.create` and `mapimage.local`.
- `mapimage.get`: `get` and `list`.
- `mapimage.create`: `create`, and `delete` and `refresh` for your own images.
- `mapimage.local`: `local`, and `delete` and `refresh` for your own images.
- `mapimage.delete.others`: `delete` for all images.
- `mapimage.refresh.others`: `refresh` for all images, and `refresh-all`.

## Config
- `allow-everyone` (default `false`)
    - if `false` players need the permissions listed above, which default to OPs.
    - if `true` everyone can use `create`, `get`, `list`, and delete and refresh their own images. `local`, `refresh-all` and deleting or refreshing images of others still need their permissions.
- `refetch-on-startup` (default `true`)
    - if `true` every image is downloaded (or re-read from its file) again on each start. Failed downloads are logged and stay on the cached version.
    - if `false` images never update, they are rendered from the pixel cache in `cache/<alias>.imap.bin` and downloaded only when that cache is missing.
- `max-size` (default `4x4`)
    - the largest map matrix `create` and `local` accept, in the same HxW format as `size`. Applies to OPs too. `0x0` disables the limit.
- `max-source-dimensions` (default `4096x4096`)
    - the largest source image accepted, in pixels, HxW. `0x0` disables the limit.
- `max-source-size` (default `25`)
    - the largest source image accepted, in MB. `0` disables the limit.
- `max-concurrent-creations` (default `2`)
    - how many images are loaded at the same time, shared by `create`, `local` and loading images on startup. Must be at least `1`.
- `creation-queue-size` (default `10`)
    - how many `create` and `local` requests wait when all slots are busy. `0` disables the queue.

## Building
Requires JDK 17 (or newer). The plugin can be built using maven:

```
mvn clean package
```

The plugin targets Java 17 to support Minecraft 1.20.x. Tested up to Minecraft 26.3.

## Questions
Add me on Discord, 'tommustbe12', and tell me what you're confused on. Thanks!

## AI usage disclosure
Version 3.0 has been developed with the help of Claude Opus 5.5.
