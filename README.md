# MapImage
A useful plugin for utility/moderation purposes that allows you to create a map corresponding to any image URL. Server needs internet on each startup for this to work, and needs to be able to access the image URL every time it starts.

## Usage
- `/mapimage create <url> [size] [alias]` downloads the image from the URL, turns it into maps and gives them to you. Include https://, or it will not work.
- `/mapimage local <filename> [size] [alias]` does the same with an image file placed in the plugin's data folder.
    - `size` is in HxW format, so 2x4 would generate a map matrix 2 high and 4 wide in maps (default 1x1). The maps start from top left and go left to right on each row until bottom right.
    - `alias` is the name the image is stored under. If left out, it is taken from the image name (with a `-2`, `-3`, ... suffix if that name is taken). Allowed characters are letters, digits, `_` and `-`.
- `/mapimage get <alias>` gives you the maps of an existing image.
- `/mapimage list [page]` lists all images by alias.
- `/mapimage delete <alias>` deletes an image you created; OPs can delete any image. Its existing maps go blank.

Images are stored in `images.yml` in the plugin's data folder. Maps created by version <2.0 (stored in `config.yml`) are moved there automatically on the first start.

## Perms
`mapimage.use` is default to op, and corresponds to the /mapimage command. Using luckperms or another permissions updater you can change this, or just change the default in the source code and build.

## Questions
Add me on Discord, 'tommustbe12', and tell me what you're confused on. Thanks!
