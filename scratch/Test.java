import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;

import java.util.ArrayList;
import java.util.List;

public final class Test {
    public static void main(String[] args) {
        List<MeshData> meshes = new ArrayList<>();
        List<ByteBufferBuilder> builders = new ArrayList<>();

        for (int t = 0; t < 49; t++) {
            ByteBufferBuilder bb = new ByteBufferBuilder(32768);
            BufferBuilder b = new BufferBuilder(bb, VertexFormat.Mode.QUADS,
                    DefaultVertexFormat.POSITION_COLOR);
            for (int i = 0; i < 1024; i++) {
                b.addVertex(0f, 0f, 0f).setColor(0xFFFFFFFF);
                b.addVertex(0f, 1f, 0f).setColor(0xFFFFFFFF);
                b.addVertex(1f, 1f, 0f).setColor(0xFFFFFFFF);
                b.addVertex(1f, 0f, 0f).setColor(0xFFFFFFFF);
            }
            meshes.add(b.build());
            builders.add(bb);
        }

        int ok = 0;
        for (int i = 0; i < meshes.size(); i++) {
            try {
                meshes.get(i).vertexBuffer();
                ok++;
            } catch (IllegalStateException e) {
                System.out.println("mesh " + i + " invalid: " + e.getMessage());
            }
        }
        System.out.println("valid " + ok + "/" + meshes.size());

        // 再模拟“关掉前一批、建后一批”，确认关闭会不会波及新批次
        for (MeshData m : meshes) m.close();
        for (ByteBufferBuilder b : builders) b.close();

        ByteBufferBuilder bb2 = new ByteBufferBuilder(32768);
        BufferBuilder b2 = new BufferBuilder(bb2, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        for (int i = 0; i < 1024; i++) {
            b2.addVertex(0f, 0f, 0f).setColor(0xFFFFFFFF);
            b2.addVertex(0f, 1f, 0f).setColor(0xFFFFFFFF);
            b2.addVertex(1f, 1f, 0f).setColor(0xFFFFFFFF);
            b2.addVertex(1f, 0f, 0f).setColor(0xFFFFFFFF);
        }
        MeshData m2 = b2.build();
        try {
            m2.vertexBuffer();
            System.out.println("second batch OK");
        } catch (IllegalStateException e) {
            System.out.println("second batch invalid: " + e.getMessage());
        }
    }
}
