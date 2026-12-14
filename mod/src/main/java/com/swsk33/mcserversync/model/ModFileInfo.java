package com.swsk33.mcserversync.model;

public class ModFileInfo {
    public String filename;
    public String sha256;
    public String sha1;
    public String sha512;
    public long fingerprint;
    public long size;
    public String type;

    public ModFileInfo() {
    }

    public ModFileInfo(String filename, String sha256, String sha1, String sha512, long fingerprint, long size, String type) {
        this.filename = filename;
        this.sha256 = sha256;
        this.sha1 = sha1;
        this.sha512 = sha512;
        this.fingerprint = fingerprint;
        this.size = size;
        this.type = type;
    }
}
