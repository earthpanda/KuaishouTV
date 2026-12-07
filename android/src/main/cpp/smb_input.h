#pragma once

#include "smb_client.h"
#include <memory>
#include <string>

// An opaque URI points to a session-owned target, never credentials or a path.
std::string playback_smb_register(std::shared_ptr<SmbTarget> target);
void playback_smb_unregister(const std::string& uri);
