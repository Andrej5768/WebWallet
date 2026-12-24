package com.andrewcorp.webwallet.imports;

import com.andrewcorp.webwallet.common.error.ApiException;
import com.andrewcorp.webwallet.common.error.ErrorCode;
import java.io.IOException;
import org.springframework.web.multipart.MultipartFile;

/** Uploaded import files. */
public final class Uploads {

    private Uploads() {}

    /** The content of the file; one that cannot be read is an invalid import file. */
    public static byte[] bytes(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (IOException e) {
            throw new ApiException(ErrorCode.INVALID_IMPORT_FILE);
        }
    }
}
