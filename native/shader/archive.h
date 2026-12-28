// archive.h: what shader.mm needs from archive.mm.
#pragma once
#include "mf_internal.h"

namespace mf {
void archive_open();                                  // finds, checks and opens the file of the last start. Cannot fail: without a file everything is built anew
void archive_close();
MTL4CompilerTaskOptions* archive_options();           // for every pipeline that is built. nil = there is no archive
void archive_remember(MTL4PipelineDescriptor* built); // this pipeline belongs into the next file. Any thread
void shader_report();                                 // [shader.mm] one line in the log: how many pipelines, how long they took
}
