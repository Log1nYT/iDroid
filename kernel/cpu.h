// SPDX-License-Identifier: GPL-3.0-or-later

// Where iOS's processes run on the phone's cores. Programs whose work nothing on the screen
// waits for (indexing, analysis, downloads of assets) are kept on the efficient cores and below
// normal priority from the moment they start; the camera service is kept there too until a
// camera opens. Everything else is left to Android's scheduler.
#pragma once

namespace idroid::cpu {

// At exec, before the program starts any thread (threads it starts inherit the placement).
void place(const char* path);
// A camera stream opened in this process: its threads may use every core again.
void camera_opened();

}  // namespace idroid::cpu
