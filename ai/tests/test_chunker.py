from funkb_ai.chunker import plan_chunks


def test_heading_keeps_sections():
    text = "# 甲\n甲的内容\n\n# 乙\n乙的内容"
    chunks = plan_chunks(text, {"strategy": "heading", "chunk_size": 200})
    assert len(chunks) == 2
    assert chunks[0].content.startswith("# 甲")
    assert chunks[1].content.startswith("# 乙")
    assert all(chunk.chunk_type == "text" for chunk in chunks)


def test_parent_child_embeds_only_children():
    text = "甲" * 100 + "\n\n" + "乙" * 100
    chunks = plan_chunks(
        text,
        {"enable_parent_child": True, "parent_chunk_size": 200, "child_chunk_size": 80, "chunk_overlap": 0},
    )
    parents = [chunk for chunk in chunks if chunk.chunk_type == "parent"]
    children = [chunk for chunk in chunks if chunk.chunk_type == "text"]
    assert parents
    assert children
    assert all(chunk.parent_index is not None for chunk in children)
    assert all(chunks[chunk.parent_index].chunk_type == "parent" for chunk in children)


def test_default_plan_is_plain_text():
    chunks = plan_chunks("只有一段很短的文字。", {"chunk_size": 512})
    assert len(chunks) == 1
    assert chunks[0].chunk_type == "text"
    assert chunks[0].parent_index is None
