package com.example.document.service;

import com.example.document.config.MinioProps;
import com.example.document.domain.Document;
import io.minio.BucketExistsArgs;
import io.minio.CopyObjectArgs;
import io.minio.CopySource;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Thin wrapper around the MinIO client so the document services can be tested without an object store. */
@Component
public class DocumentStorage {

    private static final Logger log = LoggerFactory.getLogger(DocumentStorage.class);

    /** Keys that presigned PUT URLs can write to. Objects below it are uploads, never the content of a document. */
    static final String STAGING_PREFIX = "staging/";

    private final MinioClient client;
    private final MinioClient presigner;
    private final MinioProps props;

    public DocumentStorage(@Qualifier("minioClient") MinioClient client,
            @Qualifier("presignClient") MinioClient presigner, MinioProps props) {
        this.client = client;
        this.presigner = presigner;
        this.props = props;
    }

    public String bucket() {
        return props.bucket();
    }

    /** Creates the configured bucket if it does not exist yet. */
    public void ensureBucket() {
        try {
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(props.bucket()).build())) {
                client.makeBucket(MakeBucketArgs.builder().bucket(props.bucket()).region(props.region()).build());
                log.info("Created bucket {}", props.bucket());
            }
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Object storage is unavailable", e);
        }
    }

    public String presignedPutUrl(String bucket, String objectKey, int expirySeconds) {
        return presign(Method.PUT, bucket, objectKey, expirySeconds);
    }

    public String presignedGetUrl(String bucket, String objectKey, int expirySeconds) {
        return presign(Method.GET, bucket, objectKey, expirySeconds);
    }

    private String presign(Method method, String bucket, String objectKey, int expirySeconds) {
        try {
            return presigner.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(method).bucket(bucket).object(objectKey).expiry(expirySeconds).build());
        } catch (Exception e) {
            throw new IllegalStateException("Could not presign URL for " + objectKey, e);
        }
    }

    /** Size/etag of an uploaded object, or empty if nothing was uploaded under that key. */
    public Optional<StatObjectResponse> stat(String bucket, String objectKey) {
        try {
            return Optional.of(client.statObject(StatObjectArgs.builder().bucket(bucket).object(objectKey).build()));
        } catch (ErrorResponseException e) {
            String code = e.errorResponse().code();
            if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code) || "NoSuchBucket".equals(code)) {
                return Optional.empty();
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Object storage error: " + code, e);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Object storage is unavailable", e);
        }
    }

    /**
     * Copies an object within the storage, but only if it still has the given ETag (409 otherwise). The comparison and
     * the copy are one operation of the storage server, so an upload that is running at the same time cannot get in.
     *
     * @return the ETag of the copy
     */
    public String copyIfUnchanged(String bucket, String sourceKey, String sourceEtag, String targetKey) {
        try {
            // unlike the ETag from stat, the one in a copy response comes with quotes
            return unquoted(client.copyObject(CopyObjectArgs.builder().bucket(bucket).object(targetKey)
                    .source(CopySource.builder().bucket(bucket).object(sourceKey).matchETag(sourceEtag).build())
                    .build()).etag());
        } catch (ErrorResponseException e) {
            String code = e.errorResponse().code();
            if ("PreconditionFailed".equals(code) || "NoSuchKey".equals(code) || "NoSuchObject".equals(code)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "The uploaded file changed while it was being checked - complete the upload again", e);
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Object storage error: " + code, e);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Object storage is unavailable", e);
        }
    }

    /**
     * The content of the document. Fails with 409 if the object does not have the recorded size and ETag; both are
     * taken from the response that also delivers the content.
     */
    public InputStream open(Document doc) {
        GetObjectResponse object;
        try {
            object = client.getObject(
                    GetObjectArgs.builder().bucket(doc.getBucket()).object(doc.getObjectKey()).build());
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not read " + doc.getObjectKey(), e);
        }
        String length = object.headers().get("Content-Length");
        if (length == null || !matches(doc, Long.parseLong(length), object.headers().get("ETag"))) {
            try {
                object.close();
            } catch (IOException e) {
                log.debug("Could not close {}", doc.getObjectKey(), e);
            }
            throw changed();
        }
        return object;
    }

    /** Fails with 409 (or 404 if it is gone) unless the stored object has the size and ETag recorded in the document. */
    public void verify(Document doc) {
        StatObjectResponse stat = stat(doc.getBucket(), doc.getObjectKey())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "The stored file is missing"));
        if (!matches(doc, stat.size(), stat.etag())) {
            throw changed();
        }
    }

    /**
     * Documents registered by an administrator may have no ETag; then only the size is compared. An administrator can
     * also approve a draft without completing its upload; its object can still be overwritten, so it does not count.
     */
    private static boolean matches(Document doc, long size, String etag) {
        return !doc.getObjectKey().startsWith(STAGING_PREFIX) && doc.getSizeBytes() == size
                && (doc.getEtag() == null || unquoted(doc.getEtag()).equals(unquoted(etag)));
    }

    private static String unquoted(String etag) {
        return etag == null ? null : etag.replace("\"", "");
    }

    private static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "The stored file is not the one that was approved");
    }

    public void remove(String bucket, String objectKey) {
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectKey).build());
        } catch (Exception e) {
            log.warn("Could not remove object {}/{}", bucket, objectKey, e);
        }
    }
}
