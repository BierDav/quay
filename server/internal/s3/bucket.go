package s3

import (
	"context"
	"fmt"
	"io"
	"io/fs"
	"net/url"
	"strings"
	"time"

	"github.com/minio/minio-go/v7"
	"github.com/minio/minio-go/v7/pkg/credentials"
)

// Bucket is the private S3 storage used for uploads and packaged video.
type Bucket struct {
	client *minio.Core
	name   string
}

// Open constructs a path-style client for an internal S3 endpoint.
func Open(endpoint, name, accessKey, secretKey string) (*Bucket, error) {
	u, err := url.Parse(endpoint)
	if err != nil || u.Host == "" || u.User != nil || u.RawQuery != "" ||
		u.Fragment != "" || (u.Path != "" && u.Path != "/") ||
		(u.Scheme != "http" && u.Scheme != "https") {
		return nil, fmt.Errorf("QUAY_S3_ENDPOINT must be an HTTP(S) origin")
	}
	if name == "" || accessKey == "" || secretKey == "" {
		return nil, fmt.Errorf("QUAY_S3_BUCKET, QUAY_S3_ACCESS_KEY and QUAY_S3_SECRET_KEY are required")
	}
	client, err := minio.NewCore(u.Host, &minio.Options{
		Creds: credentials.NewStaticV4(accessKey, secretKey, ""), Secure: u.Scheme == "https",
		Region: "us-east-1", BucketLookup: minio.BucketLookupPath,
	})
	if err != nil {
		return nil, err
	}
	return &Bucket{client: client, name: name}, nil
}

// PutPart sends a single fixed-size part of an upload begun before uploads were stored chunk by chunk.
func (b *Bucket) PutPart(ctx context.Context, key, uploadID string, part int, size int64, source io.Reader) error {
	_, err := b.client.PutObjectPart(ctx, b.name, key, uploadID, part, source, size, minio.PutObjectPartOptions{
		DisableContentSha256: true,
	})
	return err
}

// Complete verifies multipart sizes and assembles the staged source. A retry
// also succeeds after an earlier completion reached S3 but missed PostgreSQL.
func (b *Bucket) Complete(ctx context.Context, key, uploadID string, total, chunkSize int64) error {
	if object, err := b.client.StatObject(ctx, b.name, key, minio.StatObjectOptions{}); err == nil && object.Size == total {
		return nil
	}
	var parts []minio.CompletePart
	var marker int
	for {
		list, err := b.client.ListObjectParts(ctx, b.name, key, uploadID, marker, 1000)
		if err != nil {
			return err
		}
		for _, part := range list.ObjectParts {
			number := len(parts) + 1
			remaining := total - int64(number-1)*chunkSize
			if part.PartNumber != number || remaining <= 0 || part.Size != min(chunkSize, remaining) {
				return fmt.Errorf("S3 upload has an unexpected part at position %d", number)
			}
			parts = append(parts, minio.CompletePart{PartNumber: part.PartNumber, ETag: part.ETag})
		}
		if !list.IsTruncated {
			break
		}
		if list.NextPartNumberMarker <= marker {
			return fmt.Errorf("S3 multipart listing did not advance")
		}
		marker = list.NextPartNumberMarker
	}
	if int64(len(parts)) != 1+(total-1)/chunkSize {
		return fmt.Errorf("S3 upload is missing parts")
	}
	_, err := b.client.CompleteMultipartUpload(ctx, b.name, key, uploadID, parts, minio.PutObjectOptions{})
	return err
}

// Abort discards parts belonging to an incomplete upload.
func (b *Bucket) Abort(ctx context.Context, key, uploadID string) error {
	err := b.client.AbortMultipartUpload(ctx, b.name, key, uploadID)
	if minio.ToErrorResponse(err).Code == "NoSuchUpload" {
		return nil
	}
	return err
}

// Put stores one object, such as a chunk of an upload or a file of a
// package, in a single request that streams source without buffering it.
func (b *Bucket) Put(ctx context.Context, key string, source io.Reader, size int64, contentType string) error {
	_, err := b.client.Client.PutObject(ctx, b.name, key, source, size, minio.PutObjectOptions{
		ContentType: contentType, DisableMultipart: true, DisableContentSha256: true,
	})
	return err
}

// OpenSource returns a short-lived internal S3 URL for media inspection.
func (b *Bucket) OpenSource(ctx context.Context, key string) (*url.URL, error) {
	return b.client.PresignedGetObject(ctx, b.name, key, 100*time.Minute, nil)
}

// Get opens a seekable object for Go's HTTP range handling.
func (b *Bucket) Get(ctx context.Context, key string) (io.ReadSeekCloser, int64, time.Time, error) {
	object, err := b.client.Client.GetObject(ctx, b.name, key, minio.GetObjectOptions{})
	if err != nil {
		return nil, 0, time.Time{}, err
	}
	info, err := object.Stat()
	if err != nil {
		_ = object.Close()
		return nil, 0, time.Time{}, notExist(err)
	}
	return getObject{object}, info.Size, info.LastModified, nil
}

// getObject reports an object removed after Get as fs.ErrNotExist on Read;
// Get only stats it, and the first Read sends the GET.
type getObject struct{ *minio.Object }

func (o getObject) Read(p []byte) (int, error) {
	n, err := o.Object.Read(p)
	return n, notExist(err)
}

func notExist(err error) error {
	if err != nil && minio.ToErrorResponse(err).Code == "NoSuchKey" {
		return fs.ErrNotExist
	}
	return err
}

// List returns the size of every object under a package prefix, by key.
func (b *Bucket) List(ctx context.Context, prefix string) (map[string]int64, error) {
	listCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	objects := map[string]int64{}
	for object := range b.client.Client.ListObjects(listCtx, b.name, minio.ListObjectsOptions{
		Prefix: strings.TrimRight(prefix, "/") + "/", Recursive: true,
	}) {
		if object.Err != nil {
			return nil, object.Err
		}
		objects[object.Key] = object.Size
	}
	return objects, nil
}

// Remove removes one object or all objects under a package prefix.
func (b *Bucket) Remove(ctx context.Context, key string, prefix bool) error {
	if !prefix {
		return b.client.RemoveObject(ctx, b.name, key, minio.RemoveObjectOptions{})
	}
	listCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	for object := range b.client.Client.ListObjects(listCtx, b.name, minio.ListObjectsOptions{
		Prefix: strings.TrimRight(key, "/") + "/", Recursive: true,
	}) {
		if object.Err != nil {
			return object.Err
		}
		if err := b.client.RemoveObject(ctx, b.name, object.Key, minio.RemoveObjectOptions{}); err != nil {
			return err
		}
	}
	return nil
}
