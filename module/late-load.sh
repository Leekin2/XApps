#!/system/bin/sh
# KernelSU loaded after boot (temporary root) skips post-fs-data and runs this stage instead, right
# before it mounts the modules (from Coogle 1.6.0).
exec /system/bin/sh "${0%/*}/post-fs-data.sh"
