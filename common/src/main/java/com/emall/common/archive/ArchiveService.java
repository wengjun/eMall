package com.emall.common.archive;

public class ArchiveService {
    private final ArchiveRepository archiveRepository;

    public ArchiveService(ArchiveRepository archiveRepository) {
        this.archiveRepository = archiveRepository;
    }

    public ArchiveResult archiveBatch(ArchiveRequest request) {
        int moved = archiveRepository.moveBatch(request);
        return new ArchiveResult(request, moved, moved);
    }
}
