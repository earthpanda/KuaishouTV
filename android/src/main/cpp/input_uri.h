#pragma once
#include <string>

// The caller owns fd and keeps it open until the pipeline is NULL. Regular files
// use byte-range pull reads directly from fd; pipes remain streaming fdsrc input.
std::string playback_uri_for_fd(int fd);
