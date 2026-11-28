package com.lodview.core;

import org.joml.Matrix4f;

/** 执行层每帧所需的相机信息（世界坐标）。 */
public record FrustumInfo(Matrix4f view, Matrix4f projection,
                          double camX, double camY, double camZ) {
}
