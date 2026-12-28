// archive.mm: finished pipelines on disk for the next start, in <game folder>/metalbutter/cache. Only a cache: without it everything looks the same, it just takes longer.
//
// macOS has a cache of its own, for shader texts too, and normally that one answers first. But macOS may empty it at any time, and then this file still saves the pipeline part:
// vanilla's 220 pipelines on 16 threads take 12 ms from here instead of 140 (M5 Max). The shader texts have to be compiled again in that case; Metal offers no way to keep them.
//
// Metal believes every archive. Damaged ones made it crash (random bytes, half a file) or hang for ever (flipped bits). So the SHA-256 of the content is part of the file name,
// and a file that does not fit its name is deleted before Metal sees it.
//
// Nothing is recorded while the game loads, because that makes every new pipeline more than twice as slow with 16 threads. mf_pipeline_save builds them once more, on its own slow thread, with the caches warm.
//
// That takes 1.6 to 2 s. The end of the game does not wait for it: archive_close stops it between two pipelines, and the next start tries again. Only the last step cannot be stopped, it takes 0.2 s.
#include "archive.h"
#include <CommonCrypto/CommonDigest.h>
#include <atomic>
#include <dlfcn.h>
#include <mutex>
#include <pthread.h>
#include <sys/sysctl.h>

namespace mf {
struct Archive {
    NSString* folder = nil; NSString* key = nil;                                   // folder = nil: keep nothing. A file is called <key>-<checksum>.archive
    id<MTL4Archive> found = nil; MTL4CompilerTaskOptions* options = nil;
    std::mutex lock; NSMutableArray<MTL4PipelineDescriptor*>* built = nil;         // everything built since the start, until it is saved
};
static Archive* archive;                                                           // on the heap, so that nothing is destroyed under a thread that still runs when the process ends
static std::mutex saving;                                                          // held while mf_pipeline_save works. Outlives the archive, so a call that comes too late is harmless
static std::atomic<bool> stop{false};                                              // the game ends: drop everything and come back
static NSString* const START = @"pipelines-";                                      // only files with this name in our own folder are ever deleted

static NSString* file_name(NSData* content) {
    unsigned char sum[CC_SHA256_DIGEST_LENGTH]; CC_SHA256(content.bytes, (CC_LONG)content.length, sum); NSMutableString* s = [NSMutableString stringWithFormat:@"%@-", archive->key];
    for (int i = 0; i < 16; i++) [s appendFormat:@"%02x", sum[i]];
    [s appendString:@".archive"]; return s;
}
// GPU, macOS build, and our own build: NativeLibrary unpacks each build into a folder that is named after its content
static NSString* make_key() {
    char system[64] = "unknown"; size_t n = sizeof system; sysctlbyname("kern.osversion", system, &n, nullptr, 0); Dl_info us = {}; NSString* build = @"0";
    if (dladdr((const void*)&archive_open, &us) && us.dli_fname) build = [@(us.dli_fname) stringByDeletingLastPathComponent].lastPathComponent;
    NSString* key = [NSString stringWithFormat:@"%@%@-%s-%@", START, ctx->device.name, system, build];
    return [[key componentsSeparatedByCharactersInSet:[[NSCharacterSet characterSetWithCharactersInString:@"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-"] invertedSet]] componentsJoinedByString:@"_"];
}
static void remove_others(NSString* keep) {                                        // archives of another GPU, macOS or build, damaged ones, and what an interrupted write has left behind
    NSFileManager* files = [NSFileManager defaultManager];
    for (NSString* f in [files contentsOfDirectoryAtPath:archive->folder error:nil]) if ([f hasPrefix:START] && ![f isEqualToString:keep]) [files removeItemAtPath:[archive->folder stringByAppendingPathComponent:f] error:nil];
}

void archive_open() {
    archive = new Archive; if (ctx->cache_folder.empty()) return;
    archive->folder = @(ctx->cache_folder.c_str()); archive->key = make_key(); archive->built = [NSMutableArray new]; NSString* good = nil;
    for (NSString* f in [[NSFileManager defaultManager] contentsOfDirectoryAtPath:archive->folder error:nil]) {
        if (good || ![f hasPrefix:[archive->key stringByAppendingString:@"-"]] || ![f hasSuffix:@".archive"]) continue;
        NSString* path = [archive->folder stringByAppendingPathComponent:f]; NSData* content = [NSData dataWithContentsOfFile:path]; NSError* e = nil;
        if (!content || ![f isEqualToString:file_name(content)]) { log_line("the pipeline archive %s is damaged and gets deleted", f.UTF8String); continue; }
        archive->found = [ctx->device newArchiveWithURL:[NSURL fileURLWithPath:path] error:&e]; if (archive->found) good = f; else log_line("Metal refuses the pipeline archive %s, it gets deleted: %s", f.UTF8String, e.localizedDescription.UTF8String);
    }
    remove_others(good); if (!good) return;
    archive->options = [MTL4CompilerTaskOptions new]; archive->options.lookupArchives = @[archive->found];
}
void archive_close() { stop = true; std::lock_guard g(saving); stop = false; delete archive; archive = nullptr; }
MTL4CompilerTaskOptions* archive_options() { return archive->options; }
void archive_remember(MTL4PipelineDescriptor* built) { std::lock_guard g(archive->lock); if (archive->built) [archive->built addObject:[built copy]]; }     // a copy, because the caller may go on with his object

static bool contains(id<MTL4Archive> a, MTL4PipelineDescriptor* d) {
    if ([d isKindOfClass:MTL4ComputePipelineDescriptor.class]) return [a newComputePipelineStateWithDescriptor:(MTL4ComputePipelineDescriptor*)d error:nil] != nil;
    return [a newRenderPipelineStateWithDescriptor:d error:nil] != nil;
}
static bool record(id<MTL4Compiler> c, MTL4PipelineDescriptor* d, NSError** e) {
    if ([d isKindOfClass:MTL4ComputePipelineDescriptor.class]) return [c newComputePipelineStateWithDescriptor:(MTL4ComputePipelineDescriptor*)d compilerTaskOptions:archive->options error:e] != nil;
    return [c newRenderPipelineStateWithDescriptor:d compilerTaskOptions:archive->options error:e] != nil;
}
static mf_status stopped() { log_line("the game ends, the pipelines will be kept another time"); return MF_OK; }
static mf_status write_file(NSArray<MTL4PipelineDescriptor*>* all) {
    MTL4PipelineDataSetSerializerDescriptor* s = [MTL4PipelineDataSetSerializerDescriptor new]; s.configuration = MTL4PipelineDataSetSerializerConfigurationCaptureBinaries;      // together with CaptureDescriptors the write fails without a message
    id<MTL4PipelineDataSetSerializer> recorder = [ctx->device newPipelineDataSetSerializerWithDescriptor:s]; MTL4CompilerDescriptor* cd = [MTL4CompilerDescriptor new]; cd.pipelineDataSetSerializer = recorder;
    NSError* e = nil; id<MTL4Compiler> compiler = [ctx->device newCompilerWithDescriptor:cd error:&e]; if (!recorder || !compiler) return fail(MF_ERR_METAL, e, "recorder for the pipeline archive");
    for (MTL4PipelineDescriptor* d in all) @autoreleasepool { NSError* why = nil; if (stop) return stopped(); if (!record(compiler, d, &why)) return fail(MF_ERR_METAL, why, d.label.UTF8String ?: "pipeline archive"); }
    // under another name first, so that nobody ever sees half a file with a good name
    NSFileManager* files = [NSFileManager defaultManager]; NSString* part = [archive->folder stringByAppendingPathComponent:[NSString stringWithFormat:@"%@-%d.part", archive->key, getpid()]]; [files removeItemAtPath:part error:nil];
    if (![recorder serializeAsArchiveAndFlushToURL:[NSURL fileURLWithPath:part] error:&e]) { [files removeItemAtPath:part error:nil]; return fail(MF_ERR_METAL, e, "writing the pipeline archive"); }
    NSData* content = [NSData dataWithContentsOfFile:part options:0 error:&e]; NSString* name = content ? file_name(content) : nil;
    if (!name || rename(part.fileSystemRepresentation, [archive->folder stringByAppendingPathComponent:name].fileSystemRepresentation)) { [files removeItemAtPath:part error:nil]; return fail(MF_ERR_METAL, e, "renaming the pipeline archive"); }
    remove_others(name); log_line("%lu pipelines written for the next start, %lu bytes", (unsigned long)all.count, (unsigned long)content.length); return MF_OK;
}
}
using namespace mf;

mf_status mf_pipeline_save(void) { @autoreleasepool {
    std::lock_guard one(saving); if (!archive) return fail(MF_ERR_STATE, "mf_open has not been called");
    pthread_set_qos_class_self_np(QOS_CLASS_UTILITY, 0); shader_report();           // never in the way of a thread that draws
    NSArray<MTL4PipelineDescriptor*>* all; { std::lock_guard g(archive->lock); if (!archive->built.count) return MF_OK; all = archive->built; archive->built = nil; }
    NSUInteger missing = all.count; if (archive->found) { missing = 0; for (MTL4PipelineDescriptor* d in all) @autoreleasepool { if (stop) return stopped(); if (!contains(archive->found, d)) missing++; } }
    if (!missing) { log_line("all %lu pipelines were in the archive of the last start", (unsigned long)all.count); return MF_OK; }
    if (archive->found) log_line("%lu of %lu pipelines were not in the archive of the last start", (unsigned long)missing, (unsigned long)all.count);
    return write_file(all);
} }
